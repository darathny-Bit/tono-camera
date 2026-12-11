package app.tono.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.pow

/** Applies a look to a full-resolution JPEG and saves it to the gallery. */
object PhotoDeveloper {
    private const val LUT_SIZE = 33
    /** One photo developed at a time, so two full-resolution frames never sit in memory together. */
    private val developLock = Mutex()
    private val cubeCache = HashMap<String, FloatArray>()

    @Synchronized
    private fun cubeFor(look: ColourLook): FloatArray =
        cubeCache.getOrPut(look.id) { look.floatCube(LUT_SIZE) }

    @Volatile var lastAutoWeights = "not used yet"

    /** The look's cube, or for Auto the scene-adapted blend. */
    private fun cubeForPhoto(look: ColourLook, bitmap: Bitmap): FloatArray {
        if (look !is Look || !look.adaptive) return cubeFor(look)
        return try {
            val (cube, w) = AdaptiveColour.cubeFor(bitmap) { cubeFor(it) }
            lastAutoWeights = AdaptiveColour.VARIANTS.indices.joinToString { "${AdaptiveColour.VARIANTS[it].label} ${(w[it] * 100).toInt()}%" }
            cube
        } catch (t: Throwable) {
            lastAutoWeights = "failed (${t.message}); used Classic"
            cubeFor(Look.CLASSIC)
        }
    }

    @Volatile private var adjustedCube: Pair<String, FloatArray>? = null

    /**
     * The look's cube with Darath's colour adjustments ([ColourAdjust]) baked in after it, or null
     * when neither changes anything. One cube, so the adjustments cost no extra pass or rounding.
     */
    private fun photoCube(look: ColourLook, bitmap: Bitmap, adj: ColourAdjust.Settings): FloatArray? {
        if (adj.isIdentity) return if (look.identity) null else cubeForPhoto(look, bitmap)
        val adaptive = look is Look && look.adaptive
        val key = look.id + "|" + adj.encode()
        if (!adaptive) adjustedCube?.let { if (it.first == key) return it.second }
        val base = if (look.identity) null else cubeForPhoto(look, bitmap)
        val cube = ColourAdjust.composeFloatCube(base, LUT_SIZE, adj)
        if (!adaptive) adjustedCube = key to cube
        return cube
    }

    suspend fun developAndSave(
        context: Context,
        jpeg: ByteArray,
        rotationDegrees: Int,
        mirror: Boolean,
        look: ColourLook,
        lens: LensShot? = null,
        flash: Boolean = false,
        /** Noise left in the frame (0..255 units) for the micro-contrast pop; null = no pop. */
        popSigma: Float? = null,
        /** Darath's tone curve (Photo mode, not film recipes). */
        toneLut: FloatArray? = null,
        /**
         * Clean up noise first (NightMerge's measured-noise denoise, neural where it is strong):
         * for single frames shot at high ISO, such as flash in a dark room (ISO 2400 came out grainy).
         */
        denoise: Boolean = false,
        /** Colour adjustments chosen when the shutter was pressed. */
        adjust: ColourAdjust.Settings = ColourAdjust.current,
    ): Pair<Uri, Bitmap> = developLock.withLock { withContext(Dispatchers.Default) {
        val opts = BitmapFactory.Options().apply {
            inMutable = true
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
            ?: error("Could not decode photo")

        // CameraX tells us how far to turn the frame; the JPEG may also carry an EXIF orientation.
        val exifRotation = try {
            ExifInterface(ByteArrayInputStream(jpeg)).rotationDegrees
        } catch (_: Exception) { 0 }
        val turn = if (exifRotation != 0) exifRotation else rotationDegrees
        // A full-resolution (e.g. 50 MP) frame is too big to copy just to turn it; record the
        // rotation in EXIF instead, which every gallery honours.
        val turnInExif = lens == null && !mirror && turn != 0 &&
            bitmap.width.toLong() * bitmap.height > 20_000_000L
        val savedOrientation = if (turnInExif) turn else 0
        if (!turnInExif && (turn != 0 || mirror)) {
            val m = Matrix()
            m.postRotate(turn.toFloat())
            if (mirror) m.postScale(-1f, 1f)
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true)
            if (rotated !== bitmap) bitmap.recycle()
            bitmap = rotated
        }

        if (denoise) bitmap = NightMerge.finishBitmap(bitmap, 1f, hdr = false, rich = false, neural = true)
        // Flash: black point and S-curve first, so the look starts from a contrasty frame.
        if (flash) applyFlashTone(bitmap)
        if (toneLut != null && look !is FilmLook) ToneCurve.applyBitmap(bitmap, toneLut)
        if (popSigma != null && look !is FilmLook) applyPop(bitmap, popSigma)
        // Optics first, then the colour look: the lens draws the picture, the look develops it.
        if (lens != null) applyLens(context, bitmap, lens)
        photoCube(look, bitmap, adjust)?.let { applyCube(bitmap, it, LUT_SIZE) }
        if (look is FilmLook) applyTexture(bitmap, look.recipe, 0.0)

        val uri = save(context, bitmap)
        copyExif(context, jpeg, uri, lens, savedOrientation)
        var thumb = Bitmap.createScaledBitmap(bitmap, 240, 240 * bitmap.height / bitmap.width, true)
        bitmap.recycle()
        if (savedOrientation != 0) {
            val m = Matrix().apply { postRotate(savedOrientation.toFloat()) }
            thumb = Bitmap.createBitmap(thumb, 0, 0, thumb.width, thumb.height, m, true)
        }
        uri to thumb
    } }

    /**
     * The Leica-style micro-contrast pop ([MicroPop]) on a whole bitmap, a strip of rows at a time
     * so 50 MP pictures fit in memory. Brightness changes; colour follows a little, as in Night.
     */
    private suspend fun applyPop(bitmap: Bitmap, sigma: Float) {
        val strength = Tuning.night.pop
        if (strength <= 0f) return
        val w = bitmap.width; val h = bitmap.height
        val chroma = MicroPop.Params().chroma
        var px = IntArray(0)
        MicroPop.applyLarge(w, h, strength, sigma, MicroPop.cpuGuided,
            read = { y0, rows, dst ->
                if (px.size != rows * w) px = IntArray(rows * w)
                bitmap.getPixels(px, 0, w, 0, y0, w, rows)
                for (i in 0 until rows * w) {
                    val c = px[i]
                    dst[i] = 0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255)
                }
            },
            write = { y0, rows, before, after ->
                if (px.size != rows * w) px = IntArray(rows * w)
                bitmap.getPixels(px, 0, w, 0, y0, w, rows)
                for (i in 0 until rows * w) {
                    val l = before[i]; val l2 = after[i]
                    if (l < 0.5f || l2 == l) continue
                    val f = (l2 / l).toDouble().pow(chroma.toDouble()).toFloat()
                    val c = px[i]
                    fun ch(v: Int) = (l2 + (v - l) * f + 0.5f).toInt().coerceIn(0, 255)
                    px[i] = (c and (0xFF shl 24)) or (ch((c shr 16) and 255) shl 16) or (ch((c shr 8) and 255) shl 8) or ch(c and 255)
                }
                bitmap.setPixels(px, 0, w, 0, y0, w, rows)
            })
    }

    /** [FlashTone] on a whole bitmap: curve from a small copy, then applied a strip at a time. */
    private fun applyFlashTone(bitmap: Bitmap) {
        val w = bitmap.width; val h = bitmap.height
        val sw = minOf(w, 1024); val sh = maxOf(1, h * sw / w)
        val small = Bitmap.createScaledBitmap(bitmap, sw, sh, true)
        val sample = IntArray(sw * sh).also { small.getPixels(it, 0, sw, 0, 0, sw, sh) }
        if (small !== bitmap) small.recycle()
        val curve = FlashTone.curveFor(sample)
        val rows = maxOf(1, 4_000_000 / w)
        val strip = IntArray(w * rows)
        var y = 0
        while (y < h) {
            val n = minOf(rows, h - y)
            bitmap.getPixels(strip, 0, w, 0, y, w, n)
            FlashTone.applyCurve(strip, curve, count = w * n)
            bitmap.setPixels(strip, 0, w, 0, y, w, n)
            y += n
        }
    }

    /** Night mode: [bitmap] is the stacked frame (not yet turned); [exifJpeg] gives the metadata. */
    suspend fun developStackedAndSave(
        context: Context,
        stacked: Bitmap,
        exifJpeg: ByteArray,
        rotationDegrees: Int,
        mirror: Boolean,
        look: ColourLook,
        lens: LensShot? = null,
        /** Pop here (pictures that skipped NightMerge's finish, e.g. 25/50 MP): the noise left, 0..255 units. */
        popSigma: Float? = null,
        adjust: ColourAdjust.Settings = ColourAdjust.current,
        /** Depth already worked out while the stack was finishing ([earlyDepth]), upright. */
        early: kotlinx.coroutines.Deferred<LensRenderer.DepthMap?>? = null,
    ): Pair<Uri, Bitmap> = developLock.withLock { withContext(Dispatchers.Default) {
        var bitmap = stacked
        if (popSigma != null && look !is FilmLook) applyPop(bitmap, popSigma)
        val turn = turnFor(exifJpeg, rotationDegrees)
        // Large frames are turned with an EXIF tag rather than copied.
        val turnInExif = !mirror && turn != 0 && bitmap.width.toLong() * bitmap.height > 20_000_000L
        if (!turnInExif && (turn != 0 || mirror)) {
            val m = Matrix()
            m.postRotate(turn.toFloat())
            if (mirror) m.postScale(-1f, 1f)
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true)
            if (rotated !== bitmap) bitmap.recycle()
            bitmap = rotated
        }
        // The lens draws on the stored pixels; a picture turned by its EXIF tag tells it which way is up.
        if (lens != null) applyLens(context, bitmap, lens, if (turnInExif) turn else 0, early?.await())
        photoCube(look, bitmap, adjust)?.let { applyCube(bitmap, it, LUT_SIZE) }
        if (look is FilmLook) applyTexture(bitmap, look.recipe, 0.0)
        val uri = save(context, bitmap)
        copyExif(context, exifJpeg, uri, lens, if (turnInExif) turn else 0)
        var thumb = Bitmap.createScaledBitmap(bitmap, 240, 240 * bitmap.height / bitmap.width, true)
        bitmap.recycle()
        if (turnInExif) {
            thumb = Bitmap.createBitmap(thumb, 0, 0, thumb.width, thumb.height, Matrix().apply { postRotate(turn.toFloat()) }, true)
        }
        uri to thumb
    } }

    /**
     * Develops a RAW+JPEG pair with a film recipe: the DNG gives the picture, the phone's JPEG
     * gives the brightness to match and the EXIF to copy. Saves the result (and the DNG, if
     * [keepDng]) to the gallery. Throws if the DNG cannot be developed, so the caller can fall
     * back to the JPEG.
     */
    suspend fun developRawAndSave(
        context: Context,
        dng: File,
        jpeg: File,
        recipe: FilmRecipe,
        zoom: Double,
        mirror: Boolean,
        keepDng: Boolean,
        lens: LensShot? = null,
        adjust: ColourAdjust.Settings = ColourAdjust.current,
    ): Pair<Uri, Bitmap> = withContext(Dispatchers.Default) {
        val jpegBytes = jpeg.readBytes()
        val small = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, BitmapFactory.Options().apply { inSampleSize = 8 })
            ?: error("Could not decode the phone's JPEG")
        val px = IntArray(small.width * small.height)
        small.getPixels(px, 0, small.width, 0, 0, small.width, small.height)
        val target = RawDeveloper.meanLogLuminance(px, small.width, small.height)
        small.recycle()

        val raw = RandomAccessFile(dng, "r").use { f ->
            DngReader.read(f.channel.map(FileChannel.MapMode.READ_ONLY, 0, f.length()))
        }
        val dev = RawDeveloper(raw, recipe, zoom, target)
        dev.prepare()
        var bitmap = Bitmap.createBitmap(dev.outWidth, dev.outHeight, Bitmap.Config.ARGB_8888)
        coroutineScope {
            val h = dev.outHeight
            val stripes = Runtime.getRuntime().availableProcessors().coerceAtLeast(2) * 2
            val rowsPer = (h + stripes - 1) / stripes
            (0 until stripes).map { s ->
                async(Dispatchers.Default) {
                    val row = IntArray(dev.outWidth)
                    for (y in s * rowsPer until minOf(h, (s + 1) * rowsPer)) {
                        dev.renderRow(y, row)
                        bitmap.setPixels(row, 0, dev.outWidth, 0, y, dev.outWidth, 1)
                    }
                }
            }.awaitAll()
        }

        val turn = when (raw.orientation) {
            3 -> 180; 6 -> 90; 8 -> 270
            else -> try { ExifInterface(ByteArrayInputStream(jpegBytes)).rotationDegrees } catch (_: Exception) { 0 }
        }
        if (turn != 0 || mirror) {
            val m = Matrix()
            m.postRotate(turn.toFloat())
            if (mirror) m.postScale(-1f, 1f)
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true)
            if (rotated !== bitmap) bitmap.recycle()
            bitmap = rotated
        }

        if (lens != null) applyLens(context, bitmap, lens)
        val look = FilmLook(recipe, fromRaw = true)
        applyCube(bitmap, if (adjust.isIdentity) cubeFor(look) else ColourAdjust.composeFloatCube(cubeFor(look), LUT_SIZE, adjust), LUT_SIZE)
        // Raw data has had none of the phone's sharpening, so add a little before the recipe's own.
        applyTexture(bitmap, recipe, 0.45)

        val uri = save(context, bitmap)
        copyExif(context, jpegBytes, uri, lens)
        if (keepDng) saveDng(context, dng)
        val thumb = Bitmap.createScaledBitmap(bitmap, 240, 240 * bitmap.height / bitmap.width, true)
        bitmap.recycle()
        uri to thumb
    }

    private fun saveDng(context: Context, dng: File) {
        val name = "TONO_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$name.dng")
            put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/Tono")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return
        resolver.openOutputStream(uri)?.use { out -> dng.inputStream().use { it.copyTo(out) } }
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
    }

    private suspend fun applyCube(bitmap: Bitmap, cube: FloatArray, n: Int) = coroutineScope {
        val w = bitmap.width
        val h = bitmap.height
        val stripes = Runtime.getRuntime().availableProcessors().coerceAtLeast(2) * 2
        val rowsPer = (h + stripes - 1) / stripes
        (0 until stripes).map { s ->
            async(Dispatchers.Default) {
                val y0 = s * rowsPer
                val y1 = minOf(h, y0 + rowsPer)
                if (y0 >= y1) return@async
                val px = IntArray(w)
                for (y in y0 until y1) {
                    bitmap.getPixels(px, 0, w, 0, y, w, 1)
                    for (x in 0 until w) px[x] = lookup(px[x], cube, n)
                    bitmap.setPixels(px, 0, w, 0, y, w, 1)
                }
            }
        }.awaitAll()
    }

    private fun turnFor(exifJpeg: ByteArray, rotationDegrees: Int): Int {
        val exifRotation = try {
            ExifInterface(ByteArrayInputStream(exifJpeg)).rotationDegrees
        } catch (_: Exception) { 0 }
        return if (exifRotation != 0) exifRotation else rotationDegrees
    }

    /**
     * Starts the depth model on [picture] (same framing as the stack that [developStackedAndSave] will
     * get, before its finishing passes, which don't move anything), so depth runs while the stack is
     * still being denoised and popped. The answer is upright (turned and mirrored as the saved photo).
     */
    fun earlyDepth(
        context: Context, picture: Bitmap, exifJpeg: ByteArray, rotationDegrees: Int, mirror: Boolean,
    ): kotlinx.coroutines.Deferred<LensRenderer.DepthMap?> {
        val turn = turnFor(exifJpeg, rotationDegrees)
        val k = DepthEstimator.INPUT_LONG_SIDE.toFloat() / maxOf(picture.width, picture.height)
        val m = Matrix().apply { postScale(k, k); postRotate(turn.toFloat()); if (mirror) postScale(-1f, 1f) }
        val upright = Bitmap.createBitmap(picture, 0, 0, picture.width, picture.height, m, true)
        val app = context.applicationContext
        return ShotProcessing.scope.async(Dispatchers.IO) {
            try { DepthEstimator.estimate(app, upright) } finally { upright.recycle() }
        }
    }

    /** Depth of field, bokeh, corner darkening and glow of a simulated lens. */
    private suspend fun applyLens(
        context: Context, bitmap: Bitmap, lensUpright: LensShot, turn: Int = 0,
        early: LensRenderer.DepthMap? = null,
    ) = coroutineScope {
        val started = android.os.SystemClock.elapsedRealtime()
        val w = bitmap.width
        val h = bitmap.height
        val lens = LensRenderer.toStored(lensUpright, turn)
        val depth = if (early != null) { if (turn == 0) early else LensRenderer.toStored(early, turn) }
        else if (turn == 0) DepthEstimator.estimate(context, bitmap) else {
            // The depth model wants an upright picture: turn a small copy, then turn its answer back.
            val k = DepthEstimator.INPUT_LONG_SIDE.toFloat() / maxOf(w, h)
            val m = Matrix().apply { postScale(k, k); postRotate(turn.toFloat()) }
            val upright = Bitmap.createBitmap(bitmap, 0, 0, w, h, m, true)
            val d = DepthEstimator.estimate(context, upright)
            upright.recycle()
            d?.let { LensRenderer.toStored(it, turn) }
        }
        val depthMs = android.os.SystemClock.elapsedRealtime() - started
        val (ww, wh) = LensRenderer.workSize(w, h)
        val small = Bitmap.createScaledBitmap(bitmap, ww, wh, true)
        val work = IntArray(ww * wh)
        small.getPixels(work, 0, ww, 0, 0, ww, wh)
        if (small !== bitmap) small.recycle()
        val field = LensRenderer.prepare(work, ww, wh, depth, lens)
        val composer = field.composer(w, h)
        val stripes = Runtime.getRuntime().availableProcessors().coerceAtLeast(2) * 2
        val rowsPer = (h + stripes - 1) / stripes
        (0 until stripes).map { s ->
            async(Dispatchers.Default) {
                val px = IntArray(w)
                for (y in s * rowsPer until minOf(h, (s + 1) * rowsPer)) {
                    bitmap.getPixels(px, 0, w, 0, y, w, 1)
                    composer.row(y, px)
                    bitmap.setPixels(px, 0, w, 0, y, w, 1)
                }
            }
        }.awaitAll()
        val totalMs = android.os.SystemClock.elapsedRealtime() - started
        lastLensNote = "${lens.style.label} f/${LensStyle.formatAperture(lens.aperture)}: " +
            (if (field.hasBlur) "focus on ${field.plan?.how}" else "no blur (${field.plan?.how ?: "no depth"})") +
            ", depth $depthMs ms, total $totalMs ms"
        android.util.Log.i("TonoTiming", "lens $lastLensNote")
    }

    /** What the last lens photo did, for the settings dialog. */
    @Volatile var lastLensNote: String = "no lens photo yet"
        private set

    /** Film recipe grain, sharpness and clarity, after the colour cube. */
    private suspend fun applyTexture(bitmap: Bitmap, recipe: FilmRecipe, baseSharpen: Double) = coroutineScope {
        val w = bitmap.width
        val h = bitmap.height
        val tex = FilmTexture(recipe, w, h, seed = (System.nanoTime() and 0x7FFFFFFF).toInt(), baseSharpen = baseSharpen)
        if (!tex.active) return@coroutineScope
        val stripes = Runtime.getRuntime().availableProcessors().coerceAtLeast(2) * 2
        val rowsPer = (h + stripes - 1) / stripes
        suspend fun eachStripe(block: (Int, IntArray) -> Unit) = (0 until stripes).map { s ->
            async(Dispatchers.Default) {
                val px = IntArray(w)
                for (y in s * rowsPer until minOf(h, (s + 1) * rowsPer)) block(y, px)
            }
        }.awaitAll()
        // Pass 1 reads brightness of the whole picture; pass 2 changes pixels, so neighbours are never half-updated.
        eachStripe { y, px -> bitmap.getPixels(px, 0, w, 0, y, w, 1); tex.setLumaRow(y, px) }
        tex.prepare()
        eachStripe { y, px ->
            bitmap.getPixels(px, 0, w, 0, y, w, 1)
            tex.processRow(y, px)
            bitmap.setPixels(px, 0, w, 0, y, w, 1)
        }
    }

    /** Trilinear lookup into the packed float cube. */
    private fun lookup(argb: Int, cube: FloatArray, n: Int): Int {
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

    private fun to255(v: Float) = (v * 255f + 0.5f).toInt().coerceIn(0, 255)

    private val EXIF_TAGS = listOf(
        ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED, ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
        ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER,
        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL, ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_FLASH,
        ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
    )

    private fun copyExif(
        context: Context, jpeg: ByteArray, uri: Uri, lens: LensShot? = null, rotation: Int = 0,
    ) {
        try {
            val src = ExifInterface(ByteArrayInputStream(jpeg))
            context.contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                val dst = ExifInterface(pfd.fileDescriptor)
                for (tag in EXIF_TAGS) src.getAttribute(tag)?.let { dst.setAttribute(tag, it) }
                dst.setAttribute(ExifInterface.TAG_SOFTWARE, "Tono")
                if (lens != null && lens.style.isPlain) {
                    dst.setAttribute(
                        ExifInterface.TAG_IMAGE_DESCRIPTION,
                        "Tono depth blur at f/${LensStyle.formatAperture(lens.aperture)} (simulated)",
                    )
                } else if (lens != null) {
                    // The framing is a real crop to this focal length; the aperture is simulated.
                    dst.setAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, lens.style.focalMm.toInt().toString())
                    dst.setAttribute(
                        ExifInterface.TAG_IMAGE_DESCRIPTION,
                        "Tono ${lens.style.label} at f/${LensStyle.formatAperture(lens.aperture)} (simulated lens)",
                    )
                }
                val orientation = when (rotation) {
                    90 -> ExifInterface.ORIENTATION_ROTATE_90
                    180 -> ExifInterface.ORIENTATION_ROTATE_180
                    270 -> ExifInterface.ORIENTATION_ROTATE_270
                    else -> ExifInterface.ORIENTATION_NORMAL
                }
                dst.setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
                dst.saveAttributes()
            }
        } catch (_: Exception) {
            // Metadata is nice to have; the photo is already saved.
        }
    }

    /**
     * Very smooth areas (lens blur, plain walls) otherwise show JPEG's 8x8 blocks and 8-bit banding.
     * A faint +-1 level random dither breaks them up; it is invisible as grain.
     */
    private fun dither(bmp: Bitmap) {
        if (!bmp.isMutable || bmp.config != Bitmap.Config.ARGB_8888) return
        val w = bmp.width; val h = bmp.height
        val row = IntArray(w)
        var seed = 0x2545F491
        for (y in 0 until h) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                // Triangular noise from two cheap random draws, same for R/G/B (no colour speckle).
                seed = seed xor (seed shl 13); seed = seed xor (seed ushr 17); seed = seed xor (seed shl 5)
                val n = ((seed and 0xFF) + ((seed ushr 8) and 0xFF) - 255) / 255f
                val d = if (n > 0.5f) 1 else if (n < -0.5f) -1 else 0
                if (d == 0) continue
                val c = row[x]
                val r = (((c shr 16) and 0xFF) + d).coerceIn(0, 255)
                val g = (((c shr 8) and 0xFF) + d).coerceIn(0, 255)
                val b = ((c and 0xFF) + d).coerceIn(0, 255)
                row[x] = (c and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
            }
            bmp.setPixels(row, 0, w, 0, y, w, 1)
        }
    }

    private fun save(context: Context, bitmap: Bitmap): Uri {
        val name = "TONO_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$name.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/Tono")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Could not create gallery entry")
        dither(bitmap)
        resolver.openOutputStream(uri)!!.use { bitmap.compress(Bitmap.CompressFormat.JPEG, 97, it) }
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return uri
    }
}
