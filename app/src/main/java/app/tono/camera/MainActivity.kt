package app.tono.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraEffect
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.media3.effect.Media3Effect
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.SingleColorLut
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.ln
import kotlin.math.pow

@OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {

    private enum class Mode(val label: Int) {
        NIGHT(R.string.mode_night), PHOTO(R.string.mode_photo), VIDEO(R.string.mode_video)
    }

    private lateinit var previewView: PreviewView
    private lateinit var focusRing: FocusRing
    private lateinit var faceBoxes: FaceBoxes
    private lateinit var grid: GridOverlay
    private lateinit var shutter: ShutterButton
    private lateinit var thumbnail: ImageView
    private lateinit var zoomChips: LinearLayout
    private lateinit var dialRow: View
    private lateinit var btnDialMode: ImageButton
    private lateinit var btnEvReset: TextView
    private lateinit var btnLensStyle: TextView
    private lateinit var modeCarousel: LinearLayout
    private lateinit var lookPicker: LinearLayout
    private lateinit var lensBar: LinearLayout
    private lateinit var lensVignette: LensVignetteView
    private lateinit var btnLook: TextView
    private lateinit var btnFlash: ImageButton
    private lateinit var btnTimer: ImageButton
    private lateinit var timerBadge: TextView
    private lateinit var countdown: TextView
    private lateinit var recTime: TextView
    private lateinit var lockBadge: TextView
    private lateinit var shutterBlink: View

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var effect: Media3Effect? = null
    private var recording: Recording? = null

    private var mode = Mode.PHOTO
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var look: ColourLook = Look.CLASSIC
    private var lensStyle: LensStyle? = null
    private var lensAperture = 0.0
    private var tonemapStatus = "unknown"
    private var nightUsesExtension = false
    /** Night / Rich merge the raw sensor data (RAW+JPEG bound); off = merge the phone's JPEGs. */
    private val rawStackEnabled = true
    private var rawStackBound = false
    private var stackStatus = "not used yet"
    private lateinit var apertureWheel: ApertureWheel
    private lateinit var btnWb: TextView
    private lateinit var btnRes: TextView
    private lateinit var btnMeter: ImageButton
    private lateinit var btnHdr: TextView
    private lateinit var btnRich: TextView
    private lateinit var wbPicker: LinearLayout
    private lateinit var level: LevelIndicator
    private lateinit var nightGuide: NightGuide
    private var wbMode = CameraMetadata.CONTROL_AWB_MODE_AUTO
    private var extensionsManager: androidx.camera.extensions.ExtensionsManager? = null
    private var nightExtension = false
    private var sensorManager: android.hardware.SensorManager? = null
    /** Last tap-to-focus point, 0..1 across and down the viewfinder, and when it was set. */
    private var focusPoint: Triple<Float, Float, Long>? = null
    private var focusLocked = false
    /** The current focus point came from face tracking, not a tap. */
    private var focusFromFace = false
    /** Faces in the viewfinder (view pixels), the followed one first, and when they were seen. */
    @Volatile private var faces: List<android.graphics.RectF> = emptyList()
    private var facesAt = 0L
    private var lastFaceFocus: android.graphics.RectF? = null
    private var lastFaceFocusAt = 0L
    @Volatile private var focusDioptres: Float? = null
    /** The viewfinder's auto exposure says the scene needs flash (only reported in flash Auto). */
    @Volatile private var aeFlashRequired = false
    private val recipes by lazy { RecipeStore(this) }
    private var flashMode = ImageCapture.FLASH_MODE_AUTO
    private var timerSeconds = 0
    private var lastUri: Uri? = null
    /** True while frames are being captured (the shutter waits); merges run on afterwards. */
    private var busy = false
        set(v) {
            field = v
            // A press during a capture isn't dropped: it takes the next photo as soon as the camera is free.
            if (!v && pendingShutter) { pendingShutter = false; shutter.post { onShutter() } }
        }
    private var pendingShutter = false
    private var pendingUpdate: Updater.State.Available? = null
    private var lookStatus = "not started"

    private lateinit var updateBanner: TextView

    private val prefs by lazy { getSharedPreferences("tono", MODE_PRIVATE) }
    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val lutCache = HashMap<String, SingleColorLut>()
    private var hideExposureJob: Job? = null
    private var timerJob: Job? = null
    private var recordTicker: Job? = null

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result[Manifest.permission.CAMERA] == true || hasCamera()) startCamera()
            else Toast.makeText(this, R.string.need_camera, Toast.LENGTH_LONG).show()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashNote.install(applicationContext)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)
        bindViews()
        setupQuickPanel()
        NeuralDenoise.init(this)

        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            // Keep controls clear of the status bar, the camera cutout and curved screen edges.
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            insets
        }

        loadToneCurve()
        loadColourAdjust()
        val savedLook = prefs.getString("look", Look.CLASSIC.id)
        look = if (savedLook == FILM_LOOK) FilmLook(recipes.current()) else Look.byId(savedLook)
        flashMode = prefs.getInt("flash", ImageCapture.FLASH_MODE_AUTO)
        grid.visibility = if (prefs.getBoolean("grid", false)) View.VISIBLE else View.GONE
        grid.avoid = listOf(zoomChips, lensBar, lookPicker, wbPicker, recTime, lockBadge, updateBanner, countdown)
        lensStyle = LensStyle.byId(prefs.getString("lens", null))
        lensAperture = lensStyle?.let { st ->
            savedAperture(st)
        } ?: 0.0
        plainAperture = prefs.getString("aperture_${LensStyle.PLAIN_ID}", null)?.toDoubleOrNull()
            ?.takeIf { it == 0.0 || it in LensStyle.PLAIN_APERTURES } ?: 0.0
        if (lensStyle != null || plainAperture > 0.0) DepthEstimator.warmUp(this)

        setupTopBar()
        setupModeCarousel()
        setupGestures()
        setupExposure()
        setupBottom()
        setupOrientation()
        setupUpdates()
        showLastCrash()
        setupWhiteBalance()
        setupResolution()
        sensorManager = getSystemService(android.hardware.SensorManager::class.java)
        loadLatestThumbnail()

        if (hasCamera()) startCamera()
        else permissionLauncher.launch(
            arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        )
    }

    private fun bindViews() {
        apertureWheel = findViewById(R.id.apertureWheel)
        btnWb = findViewById(R.id.btnWb)
        btnRes = findViewById(R.id.btnRes)
        btnHdr = findViewById(R.id.btnHdr)
        btnRich = findViewById(R.id.btnRich)
        wbPicker = findViewById(R.id.wbPicker)
        level = findViewById(R.id.level)
        nightGuide = findViewById(R.id.nightGuide)
        previewView = findViewById(R.id.preview)
        focusRing = findViewById(R.id.focusRing)
        faceBoxes = findViewById(R.id.faceBoxes)
        grid = findViewById(R.id.grid)
        shutter = findViewById(R.id.shutter)
        thumbnail = findViewById(R.id.thumbnail)
        zoomChips = findViewById(R.id.zoomChips)
        dialRow = findViewById(R.id.dialRow)
        btnDialMode = findViewById(R.id.btnDialMode)
        btnEvReset = findViewById(R.id.btnEvReset)
        btnLensStyle = findViewById(R.id.btnLensStyle)
        modeCarousel = findViewById(R.id.modeCarousel)
        lookPicker = findViewById(R.id.lookPicker)
        lensBar = findViewById(R.id.lensBar)
        lensVignette = findViewById(R.id.lensVignette)
        btnLook = findViewById(R.id.btnLook)
        btnFlash = findViewById(R.id.btnFlash)
        btnTimer = findViewById(R.id.btnTimer)
        timerBadge = findViewById(R.id.timerBadge)
        countdown = findViewById(R.id.countdown)
        recTime = findViewById(R.id.recTime)
        lockBadge = findViewById(R.id.lockBadge)
        btnMeter = findViewById(R.id.btnMeter)
        shutterBlink = findViewById(R.id.shutterBlink)
        updateBanner = findViewById(R.id.updateBanner)
        previewView.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        previewView.scaleType = PreviewView.ScaleType.FILL_CENTER
    }

    private fun hasCamera() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasMic() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    // ---------------------------------------------------------------- top bar

    private fun setupTopBar() {
        updateFlashIcon()
        btnFlash.setOnClickListener {
            flashMode = when (flashMode) {
                ImageCapture.FLASH_MODE_AUTO -> ImageCapture.FLASH_MODE_ON
                ImageCapture.FLASH_MODE_ON -> ImageCapture.FLASH_MODE_OFF
                else -> ImageCapture.FLASH_MODE_AUTO
            }
            prefs.edit().putInt("flash", flashMode).apply()
            imageCapture?.flashMode = flashMode
            updateFlashIcon()
            tap(it)
        }

        btnTimer.setOnClickListener {
            timerSeconds = when (timerSeconds) { 0 -> 3; 3 -> 10; else -> 0 }
            timerBadge.text = if (timerSeconds == 0) "" else "${timerSeconds}s"
            timerBadge.visibility = if (timerSeconds == 0) View.GONE else View.VISIBLE
            markOn(btnTimer, timerSeconds > 0)
            tap(it)
        }

        val btnGrid = findViewById<ImageButton>(R.id.btnGrid)
        markOn(btnGrid, grid.visibility == View.VISIBLE)
        btnGrid.setOnClickListener {
            val show = grid.visibility != View.VISIBLE
            grid.visibility = if (show) View.VISIBLE else View.GONE
            prefs.edit().putBoolean("grid", show).apply()
            markOn(btnGrid, show)
            tap(it)
        }

        // Metering: Matrix -> Centre-weighted -> Spot, kept between launches.
        metering = Metering.of(prefs.getString("metering", null))
        updateMeterButton()
        btnMeter.setOnClickListener {
            setMetering(metering.next())
            tap(it)
        }

        btnLook.text = look.label
        btnLook.setOnClickListener {
            val open = lookPicker.visibility != View.VISIBLE
            closePickers()
            if (open) reveal(lookPicker)
            tap(it)
        }
        btnLensStyle.setOnClickListener {
            val open = lensBar.visibility != View.VISIBLE
            closePickers()
            if (open) reveal(lensBar)
            tap(it)
        }
        buildLookPicker()
        buildLensBar()
    }

    /** A light tick for every tap on a control, like the stock camera. */
    private fun tap(v: View) {
        v.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
    }

    /** Gold icon for a quick setting that is on (grid, timer). */
    private fun markOn(b: ImageView, on: Boolean) {
        b.imageTintList = if (on) android.content.res.ColorStateList.valueOf(getColor(R.color.accent)) else null
    }

    /** Show a drop-down picker with a short fade and settle, rather than popping in. */
    private fun reveal(v: View) {
        v.animate().cancel()
        v.alpha = 0f
        v.scaleX = 0.96f; v.scaleY = 0.96f
        v.visibility = View.VISIBLE
        v.post { v.pivotX = v.width / 2f; v.pivotY = 0f }
        v.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160)
            .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
    }

    /** Close every drop-down picker (lens style, look, white balance). */
    private fun closePickers() {
        for (v in listOf(lensBar, lookPicker, wbPicker)) { v.animate().cancel(); v.alpha = 1f; v.scaleX = 1f; v.scaleY = 1f; v.visibility = View.GONE }
    }

    // ---------------------------------------------------------------- lens styles

    private fun lensAllowed() = mode == Mode.PHOTO && lensFacing == CameraSelector.LENS_FACING_BACK

    private fun activeLens(): LensStyle? = lensStyle?.takeIf { lensAllowed() }

    private fun buildLensBar() {
        lensBar.removeAllViews()
        if (!lensAllowed()) lensBar.visibility = View.GONE
        val active = activeLens()
        // The top bar chip names the lens style in use; the picker drops down from it.
        btnLensStyle.visibility = if (lensAllowed()) View.VISIBLE else View.GONE
        btnLensStyle.text = active?.label ?: getString(R.string.lens_style_none)
        btnLensStyle.setTextColor(if (active != null) getColor(R.color.accent) else getColor(R.color.fg))
        androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(btnLensStyle,
            android.content.res.ColorStateList.valueOf(if (active != null) getColor(R.color.accent) else getColor(R.color.fg)))
        fun chip(label: String, selected: Boolean, onClick: () -> Unit) = pickerChip(label, selected) {
            onClick()
            lensBar.visibility = View.GONE
        }
        lensBar.addView(chip(getString(R.string.lens_off), active == null) { setLens(null) })
        for (st in LensStyle.ALL) {
            lensBar.addView(chip(st.label, active?.id == st.id) { setLens(st) })
        }
        updateApertureWheel()
        updateLensVignette()
    }

    /** The aperture last chosen for [st]; it stays until changed (also across lens off/on and restarts). */
    private fun savedAperture(st: LensStyle): Double =
        (prefs.getString("aperture_${st.id}", null) ?: prefs.getString("lensAperture", null))
            ?.toDoubleOrNull()?.takeIf { it in st.apertures } ?: st.maxAperture

    /**
     * The aperture ring by the shutter. With a lens style it sets that lens's f-stop. With no lens
     * style it sets a plain depth blur at the camera's own framing (Darath, 2026-12-07); its last
     * stop is remembered, and "Off" (the end of the ring) turns the blur off.
     */
    private fun updateApertureWheel() {
        // Brightness on the dial: chosen with the dial button, after a tap on the viewfinder, or
        // wherever there is no aperture (Night, Video, front camera).
        val ev = dialEv || !lensAllowed()
        btnDialMode.setImageResource(if (ev) R.drawable.ic_sun else R.drawable.ic_aperture)
        btnDialMode.isEnabled = lensAllowed()
        btnDialMode.imageAlpha = if (lensAllowed()) 255 else 140
        btnDialMode.contentDescription = getString(if (ev) R.string.brightness else R.string.aperture)
        apertureWheel.visibility = View.VISIBLE
        updateEvReset()
        if (ev) { showEvDial(); return }
        apertureWheel.labelFor = { ApertureWheel.apertureLabel(it) }
        apertureWheel.selectedLabel = { ApertureWheel.apertureLabel(it) }
        apertureWheel.onTouched = null
        val active = activeLens()
        if (active == null) {
            apertureWheel.dimmed = plainAperture <= 0.0
            apertureWheel.setStops(LensStyle.PLAIN_APERTURES + 0.0, plainAperture)
            apertureWheel.onChange = { f ->
                plainAperture = f
                prefs.edit().putString("aperture_${LensStyle.PLAIN_ID}", f.toString()).apply()
                apertureWheel.dimmed = f <= 0.0
                if (f > 0.0) DepthEstimator.warmUp(this)
            }
            return
        }
        apertureWheel.dimmed = false
        apertureWheel.setStops(active.apertures, lensAperture)
        apertureWheel.onChange = { f ->
            lensAperture = f
            prefs.edit().putString("lensAperture", f.toString()).putString("aperture_${active.id}", f.toString()).apply()
            updateLensVignette()
        }
    }

    /** Plain depth blur's f-stop with no lens style; 0 = off. */
    private var plainAperture = 0.0

    /** The plain depth-blur "lens" for the current zoom, when the ring is set with no lens style. */
    private fun plainStyle(): LensStyle? {
        if (!lensAllowed() || plainAperture <= 0.0) return null
        val effective = (camera?.cameraInfo?.zoomState?.value?.zoomRatio ?: 1f) * zoomBase()
        return LensStyle.plain(mainEquivalentFocal() * effective)
    }

    private fun updateLensVignette() {
        val active = activeLens()
        lensVignette.setStops(
            if (active == null) 0.0
            else active.vignetteStops * (0.12 + 0.88 * active.openness(lensAperture, 1.5))
        )
    }

    private fun setLens(st: LensStyle?) {
        val before = lensStyle
        lensStyle = st
        if (st != null) prefs.edit().putString("lastLens", st.id).apply()
        if (st != null && (st.id != before?.id || lensAperture !in st.apertures)) lensAperture = savedAperture(st)
        // Full-resolution capture is for plain photos; lens styles work at the standard size.
        if ((st == null) != (before == null) && hiResWanted() && mode == Mode.PHOTO) {
            lensStyle = st
            bindCamera(keepLock = true)
        }
        prefs.edit().putString("lens", st?.id).putString("lensAperture", lensAperture.toString()).apply()
        buildLensBar()
        if (st != null) DepthEstimator.warmUp(this)
        applyLensFraming(leaving = st == null && before != null)
    }

    /** The main camera's focal length on a 36 x 24 mm frame (a Pixel 9's is about 24 mm). */
    @OptIn(ExperimentalCamera2Interop::class)
    private fun mainEquivalentFocal(): Double {
        if (lens != Lens.MAIN) return DEFAULT_MAIN_FOCAL
        return try {
            val info = Camera2CameraInfo.from(camera!!.cameraInfo)
            val f = info.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)!![0]
            val size = info.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)!!
            val equiv = f * 43.27 / kotlin.math.hypot(size.width.toDouble(), size.height.toDouble())
            if (equiv in 20.0..30.0) equiv else DEFAULT_MAIN_FOCAL
        } catch (_: Throwable) {
            DEFAULT_MAIN_FOCAL
        }
    }

    /** Crop the main camera to the lens style's field of view, or go back to 1x when leaving. */
    private fun applyLensFraming(leaving: Boolean = false) {
        val st = activeLens()
        zoomChips.visibility = if (st != null) View.GONE else if (zoomChips.childCount > 1) View.VISIBLE else View.GONE
        if (st != null) goToZoom((st.focalMm / mainEquivalentFocal()).toFloat().coerceAtLeast(1f))
        else if (leaving) goToZoom(1f)
    }

    private fun updateFlashIcon() {
        btnFlash.setImageResource(
            when (flashMode) {
                ImageCapture.FLASH_MODE_ON -> R.drawable.ic_flash_on
                ImageCapture.FLASH_MODE_OFF -> R.drawable.ic_flash_off
                else -> R.drawable.ic_flash_auto
            }
        )
    }

    /** One choice in a drop-down picker: 44 dp tall, white pill when chosen. */
    private fun pickerChip(label: String, selected: Boolean, onClick: (View) -> Unit) = TextView(this).apply {
        text = label
        textSize = 14f
        gravity = Gravity.CENTER
        minHeight = dp(44); minWidth = dp(48)
        setPadding(dp(14), 0, dp(14), 0)
        setTextColor(if (selected) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
        background = if (selected)
            ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_chip_selected) else null
        setOnClickListener { tap(it); onClick(it) }
    }

    private fun buildLookPicker() {
        lookPicker.removeAllViews()
        for (l in Look.ALL) {
            lookPicker.addView(pickerChip(l.label, l.id == look.id) {
                setLook(l)
                lookPicker.visibility = View.GONE
            })
        }
        // Film recipes: opens the recipe list; the chip shows the recipe in use.
        lookPicker.addView(pickerChip(getString(R.string.look_film), look is FilmLook) {
            lookPicker.visibility = View.GONE
            RecipeSheet(this@MainActivity, recipes, rawNote, onRawChanged = { bindCamera(keepLock = true) }) { r -> setLook(FilmLook(r)) }.showPicker()
        })
        btnLook.text = look.label
    }

    private fun setLook(l: ColourLook) {
        val rebind = (l is FilmLook) != (look is FilmLook) && recipes.rawEnabled
        look = l
        prefs.edit().putString("look", if (l is FilmLook) FILM_LOOK else l.id).apply()
        buildLookPicker()
        applyLookToPreview()
        if (rebind && mode == Mode.PHOTO) bindCamera(keepLock = true)
    }

    private fun lookFailed(reason: String) {
        lookStatus = "live look FAILED ($reason)"
        Toast.makeText(this, "Live look not working in the viewfinder: $reason", Toast.LENGTH_LONG).show()
    }

    private fun lutFor(l: ColourLook): SingleColorLut =
        lutCache.getOrPut(l.id) { SingleColorLut.createFromCube(l.cube(33)) }

    /**
     * Viewfinder cube with the tone curve first, then the look, then the colour adjustments (the
     * photo's order). It is a guide: the viewfinder starts from the phone's own contrasty picture,
     * the photo from a flatter RAW develop, so the photo comes out a little lighter than this.
     */
    private var curveLut: Pair<String, SingleColorLut>? = null
    private fun lutWithCurve(l: ColourLook, withCurve: Boolean): SingleColorLut {
        val adj = colourAdjust
        val key = l.id + "|" + (if (withCurve) toneCurve.encode() else "-") + "|" + adj.encode()
        curveLut?.let { if (it.first == key) return it.second }
        val lut = toneLut
        val size = 33; val n = (size - 1).toDouble()
        val a = DoubleArray(3); val b = DoubleArray(3); val scratch = DoubleArray(11)
        val cube = Array(size) { ri -> Array(size) { gi -> IntArray(size) { bi ->
            if (withCurve) ToneCurve.mapRgb(ri / n, gi / n, bi / n, lut, a) else { a[0] = ri / n; a[1] = gi / n; a[2] = bi / n }
            if (l.identity) { b[0] = a[0]; b[1] = a[1]; b[2] = a[2] } else l.map(a[0], a[1], a[2], b)
            if (!adj.isIdentity) ColourAdjust.map(adj, b[0], b[1], b[2], b, scratch)
            fun c8(v: Double) = (v * 255.0 + 0.5).toInt().coerceIn(0, 255)
            (0xFF shl 24) or (c8(b[0]) shl 16) or (c8(b[1]) shl 8) or c8(b[2])
        } } }
        return SingleColorLut.createFromCube(cube).also { curveLut = key to it }
    }

    private fun applyLookToPreview() {
        val e = effect ?: return
        try {
            val withCurve = mode == Mode.PHOTO && look !is FilmLook && !toneCurve.isIdentity
            val adjusted = !colourAdjust.isIdentity
            e.setEffects(when {
                withCurve || adjusted -> listOf(lutWithCurve(look, withCurve))
                look.identity -> emptyList()
                else -> listOf(lutFor(look))
            })
        } catch (t: Throwable) {
            Log.e(TAG, "Could not apply look", t)
            lookFailed("set look: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    // ---------------------------------------------------------------- modes

    private fun setupModeCarousel() {
        modeCarousel.removeAllViews()
        for (m in Mode.entries) {
            val tv = TextView(this).apply {
                text = getString(m.label)
                textSize = 15f
                setShadowLayer(6f, 0f, 1f, 0xCC000000.toInt())
                setPadding(dp(18), 0, dp(18), 0)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT
                )
                setOnClickListener { setMode(m) }
            }
            modeCarousel.addView(tv)
        }
        modeCarousel.post { styleCarousel(animate = false) }
    }

    private fun styleCarousel(animate: Boolean) {
        for (i in 0 until modeCarousel.childCount) {
            val tv = modeCarousel.getChildAt(i) as TextView
            val selected = i == mode.ordinal
            tv.setTextColor(if (selected) getColor(R.color.accent) else getColor(R.color.fg_dim))
            tv.paint.isFakeBoldText = selected
            tv.invalidate()
        }
        val strip = modeCarousel.parent as View
        val child = modeCarousel.getChildAt(mode.ordinal) ?: return
        val target = strip.width / 2f - (child.left + child.width / 2f)
        if (animate) modeCarousel.animate().translationX(target).setDuration(220).start()
        else modeCarousel.translationX = target
    }

    private fun setMode(m: Mode) {
        if (m == mode || recording != null || busy) return
        mode = m
        closePickers()
        modeCarousel.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        styleCarousel(animate = true)
        shutter.style = if (m == Mode.VIDEO) ShutterButton.Style.VIDEO else ShutterButton.Style.PHOTO
        btnFlash.visibility = if (m == Mode.PHOTO) View.VISIBLE else View.GONE
        findViewById<View>(R.id.bottomScrim).visibility = if (m == Mode.VIDEO) View.VISIBLE else View.GONE
        val lp = previewView.layoutParams as ConstraintLayout.LayoutParams
        lp.dimensionRatio = if (m == Mode.VIDEO) "9:16" else "3:4"
        previewView.layoutParams = lp
        // The tall video frame runs under the controls, like the stock app; keep zoom above them.
        val zp = zoomChips.layoutParams as ConstraintLayout.LayoutParams
        if (m == Mode.VIDEO) {
            zp.bottomToBottom = ConstraintLayout.LayoutParams.UNSET
            zp.bottomToTop = R.id.dialRow
        } else {
            zp.bottomToTop = ConstraintLayout.LayoutParams.UNSET
            zp.bottomToBottom = R.id.preview
        }
        zoomChips.layoutParams = zp
        bindCamera()
    }

    // ---------------------------------------------------------------- camera

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            cameraProvider = provider
            bindCamera()
            try {
                val ext = androidx.camera.extensions.ExtensionsManager.getInstanceAsync(this, provider)
                ext.addListener({
                    try {
                        extensionsManager = ext.get()
                        nightExtension = extensionsManager!!.isExtensionAvailable(
                            CameraSelector.DEFAULT_BACK_CAMERA, androidx.camera.extensions.ExtensionMode.NIGHT
                        )
                        Log.i(TAG, "Night extension available: $nightExtension")
                        if (mode == Mode.NIGHT) bindCamera()
                    } catch (t: Throwable) {
                        Log.w(TAG, "No camera extensions", t)
                    }
                }, ContextCompat.getMainExecutor(this))
            } catch (t: Throwable) {
                Log.w(TAG, "No camera extensions", t)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /**
     * [keepLock]: a rebind on the same camera (resolution, Rich, film RAW, after a full-sensor
     * shot) keeps the AE/AF lock; a mode, camera or lens change ends it.
     */
    @SuppressLint("RestrictedApi")
    private fun bindCamera(keepLock: Boolean = false) {
        val provider = cameraProvider ?: return
        if (!keepLock) releaseLock(rebase = false)
        provider.unbindAll()
        effect?.close()
        effect = null
        lutCache.clear()

        val ratio = if (mode == Mode.VIDEO) AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
        else AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        val selector = ResolutionSelector.Builder().setAspectRatioStrategy(ratio).build()

        val previewBuilder = Preview.Builder().setResolutionSelector(selector)
        reportPreviewFrames(previewBuilder)
        val targets = if (mode == Mode.VIDEO) CameraEffect.PREVIEW or CameraEffect.VIDEO_CAPTURE
        else CameraEffect.PREVIEW
        val newEffect = try {
            Media3Effect(this, targets, ContextCompat.getMainExecutor(this)) { t ->
                Log.e(TAG, "Look effect failed", t)
                lookFailed("effect error: ${t.javaClass.simpleName}: ${t.message}")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Look effect unavailable", t)
            lookFailed("effect create: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
        effect = newEffect

        if (lensFacing == CameraSelector.LENS_FACING_BACK) findLenses(provider)
        if (lensFacing != CameraSelector.LENS_FACING_BACK) lens = Lens.MAIN
        val baseSelector = when (lens) {
            Lens.WIDE -> wideInfo?.cameraSelector
            Lens.TELE -> teleInfo?.cameraSelector
            Lens.MAIN -> null
        } ?: CameraSelector.Builder().requireLensFacing(lensFacing).build()
        // Night and Rich stack RAW frames when the lens offers RAW; then the phone's own night mode is not used.
        // Standard shots (12 MP) and super-res (25/50 MP) both start from RAW frames.
        // Lens styles too (Darath: "We should always raw stack"); RAW ignores the zoom, so the merge crops to the framing.
        val photoStackWanted = mode == Mode.PHOTO && look !is FilmLook &&
            (resLevel() == 0 || Tuning.superRes.useRaw) &&
            !(resLevel() == 2 && maxRes != null)
        val stackRaw = rawStackEnabled && (mode == Mode.NIGHT || (mode == Mode.PHOTO && (richActive() || photoStackWanted))) &&
            rawSupported(provider, baseSelector)
        rawStackBound = stackRaw
        val useNightExt = !stackRaw && mode == Mode.NIGHT && lens == Lens.MAIN && extensionsManager?.let {
            try { it.isExtensionAvailable(baseSelector, androidx.camera.extensions.ExtensionMode.NIGHT) } catch (_: Throwable) { false }
        } == true
        val cameraSelector = if (useNightExt)
            extensionsManager!!.getExtensionEnabledCameraSelector(baseSelector, androidx.camera.extensions.ExtensionMode.NIGHT)
        else baseSelector
        nightUsesExtension = useNightExt

        // Steady viewfinder (the phone's own preview stabilisation), most useful at 2x / the 50mm style.
        // Some setups (for example RAW + JPEG stacking) can't be bound with it: a failure is remembered for
        // that setup only, so video, film and the other lenses still get it.
        val rawBound = mode != Mode.VIDEO && (stackRaw ||
            (mode == Mode.PHOTO && look is FilmLook && recipes.rawEnabled && rawSupported(provider, cameraSelector)))
        stabiliseKey = "$mode/$lens/${if (rawBound) "raw" else "jpeg"}"
        stabilisedPreview = false
        if (!stabiliseFailed && mode != Mode.NIGHT) try {
            val info = provider.availableCameraInfos.firstOrNull { baseSelector.filter(listOf(it)).isNotEmpty() }
            if (info != null && Preview.getPreviewCapabilities(info).isStabilizationSupported) {
                previewBuilder.setPreviewStabilizationEnabled(true)
                stabilisedPreview = true
            }
        } catch (t: Throwable) { Log.w(TAG, "Preview stabilisation check failed", t) }
        val preview = previewBuilder.build()
        preview.setSurfaceProvider(previewView.surfaceProvider)

        val group = UseCaseGroup.Builder().addUseCase(preview)
        if (mode != Mode.VIDEO) {
            val raw = stackRaw || (mode == Mode.PHOTO && look is FilmLook && recipes.rawEnabled && rawSupported(provider, cameraSelector))
            val hiRes = mode == Mode.PHOTO && hiResWanted() && !raw && activeLens() == null
            val icSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(ratio)
                .setResolutionStrategy(androidx.camera.core.resolutionselector.ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                .apply {
                    if (hiRes) setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
                }
                .build()
            val builder = ImageCapture.Builder()
                .setCaptureMode(
                    when {
                        raw || mode == Mode.NIGHT -> ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
                        hiRes -> ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
                        else -> ImageCapture.CAPTURE_MODE_ZERO_SHUTTER_LAG // falls back to minimize-latency
                    }
                )
                .setResolutionSelector(icSelector)
                .setFlashMode(flashMode)
                .setTargetRotation(currentRotation)
            if (raw) {
                builder.setOutputFormat(ImageCapture.OUTPUT_FORMAT_RAW_JPEG)
                rawLensShading(builder)
            }
            val ic = builder.build()
            imageCapture = ic
            videoCapture = null
            group.addUseCase(ic)
        } else {
            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(Quality.UHD, androidx.camera.video.FallbackStrategy.lowerQualityThan(Quality.UHD)))
                .build()
            val vc = VideoCapture.withOutput(recorder)
            vc.targetRotation = currentRotation
            videoCapture = vc
            imageCapture = null
            group.addUseCase(vc)
        }
        newEffect?.let { group.addEffect(it) }

        camera = try {
            provider.bindToLifecycle(this, cameraSelector, group.build())
        } catch (t: Throwable) {
            if (stabilisedPreview) {
                // Try again without stabilisation before giving up the live look.
                Log.w(TAG, "Bind with preview stabilisation failed, retrying without", t)
                stabiliseFailed = true
                provider.unbindAll()
                newEffect?.close()
                effect = null
                bindCamera(keepLock)
                return
            }
            Log.e(TAG, "Bind with look failed, retrying without", t)
            lookFailed("bind: ${t.javaClass.simpleName}: ${t.message}")
            provider.unbindAll()
            newEffect?.close()
            effect = null
            val plain = UseCaseGroup.Builder().addUseCase(preview)
            imageCapture?.let { plain.addUseCase(it) }
            videoCapture?.let { plain.addUseCase(it) }
            provider.bindToLifecycle(this, cameraSelector, plain.build())
        }
        if (effect != null) lookStatus = "live look active"
        applyLookToPreview()
        useNeutralTonemap()
        updateResLabel()
        btnWb.text = wbLabel(wbMode)
        setupZoomChips()
        val kept = meterLock != null
        if (!kept) {
            focusPoint = null
            focusLocked = false
        }
        buildLensBar()
        // A rebind for a lens hop already carries its zoom; otherwise frame for the lens style.
        if (activeLens() != null && lens == Lens.MAIN) applyLensFraming()
        else if (activeLens() != null) zoomChips.visibility = View.GONE
        if (kept) {
            // The held exposure and focus are in the capture options again; the dial keeps its setting.
            setEv(evShown)
            showLockBadge()
        } else {
            resetExposure()
            if (hintJob?.isActive != true) lockBadge.visibility = View.GONE
            focusRing.hide()
            previewView.post { applyBaseMetering() }
        }
        btnFlash.visibility =
            if (mode == Mode.PHOTO && hasFlash()) View.VISIBLE
            else View.GONE
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun reportPreviewFrames(builder: Preview.Builder) {
        Camera2Interop.Extender(builder).setSessionCaptureCallback(
            object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult,
                ) {
                    focusDioptres = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
                    result.get(CaptureResult.CONTROL_AE_STATE)?.let {
                        aeState = it
                        // Locked (manual exposure) the camera stops reporting this: keep the lock's own answer.
                        if (meterLock == null) aeFlashRequired = it == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED
                    }
                    lastSettled = MaxResCapture.settledFrom(result)
                    val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                    CaptureTimings.previewFrame(ts)
                }
            }
        )
    }

    /**
     * Ask the camera for a plain sRGB tone curve instead of its own contrasty one, so the look
     * starts from a calm, neutral image. Skipped if the camera doesn't offer it.
     */
    /** Night's own long exposure (time ns, ISO) while a Night burst is being taken, else null. */
    private var manualNight: Pair<Long, Int>? = null

    /**
     * Night exposure like a long-exposure camera: each frame exposes as long as the hand shake
     * allows (up to 1/2 s when braced), at the lowest ISO that gets the brightness. Fewer, cleaner
     * frames beat many noisy ones. Returns a description, or null if the camera has no manual control.
     */
    @OptIn(ExperimentalCamera2Interop::class)
    private fun planNightExposure(hdr: Boolean): String? {
        val cam = camera ?: return null
        val st = lastSettled ?: return null
        val e = st.exposureNs ?: return null
        val iso = st.iso ?: return null
        val info = Camera2CameraInfo.from(cam.cameraInfo)
        val caps = info.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return null
        if (CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR !in caps) return null
        val isoR = info.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: return null
        val expR = info.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: return null
        // Brighter than the viewfinder (night photos should look like dusk); HDR a touch darker.
        // RAW: expose for the highlights (the developer brightens the clean merge); JPEG: expose bright.
        val total = e.toDouble() * iso * when {
            rawStackBound -> if (hdr) 0.5 else 1.0
            hdr -> 0.7
            else -> 2.6
        }
        val capMs = when {
            shake < 0.015f -> 500L   // braced or on a surface
            shake < 0.05f -> 250L
            shake < 0.12f -> 125L
            else -> 66L
        }
        // Wind or people moving: short frames, so leaves and faces stay sharp (the merge takes the noise out).
        val moving = sceneMotion >= Tuning.night.motionThreshold
        val cap = minOf((if (moving) minOf(capMs, Tuning.night.motionNightMs) else capMs) * 1_000_000L, expR.upper)
        val t = (total / isoR.lower).toLong().coerceIn(maxOf(expR.lower, e.coerceAtMost(cap)), cap)
        val newIso = (total / t).roundToInt().coerceIn(isoR.lower, isoR.upper)
        manualNight = t to newIso
        useNeutralTonemap()
        return "preview ${e / 1_000_000.0}ms ISO$iso -> ${t / 1_000_000}ms ISO$newIso (shake ${"%.3f".format(shake)}, motion ${"%.3f".format(sceneMotion)})"
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun useNeutralTonemap() {
        val cam = camera ?: return
        try {
            val modes = Camera2CameraInfo.from(cam.cameraInfo)
                .getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
                ?: IntArray(0)
            val options = CaptureRequestOptions.Builder()
            if (wbMode != CameraMetadata.CONTROL_AWB_MODE_AUTO) {
                options.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, wbMode)
            }
            if (mode == Mode.NIGHT && !nightUsesExtension) {
                // Allow the slowest frame rate the camera offers, so each frame can expose longer
                // at a lower ISO: less noise going into the stack.
                val ranges = Camera2CameraInfo.from(cam.cameraInfo)
                    .getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ranges?.minWithOrNull(compareBy<android.util.Range<Int>>({ it.lower }, { it.upper }))?.let {
                    options.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
                    Log.i(TAG, "Night fps range $it")
                }
            }
            manualNight?.let { (t, iso) ->
                options.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                options.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, t)
                options.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, iso)
                options.setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION, t)
                options.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true)
            }
            addLockOptions(options)
            if (CameraMetadata.TONEMAP_MODE_PRESET_CURVE !in modes) {
                tonemapStatus = "phone default (no sRGB preset; RAW photos use Tono's own curve)"
                Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(options.build())
                return
            }
            options
                .setCaptureRequestOption(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_PRESET_CURVE)
                .setCaptureRequestOption(CaptureRequest.TONEMAP_PRESET_CURVE, CameraMetadata.TONEMAP_PRESET_CURVE_SRGB)
            Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(options.build())
            tonemapStatus = "neutral sRGB curve"
        } catch (t: Throwable) {
            Log.w(TAG, "Neutral tone curve not applied", t)
        }
    }

    // ---------------------------------------------------------------- zoom

    /**
     * Pixels reach the ultrawide and telephoto either through the main (logical) camera's zoom
     * range, or as separate back cameras. We support both: chips are "effective" zoom values
     * relative to the main camera's 1x, like the stock app.
     */
    private enum class Lens { MAIN, WIDE, TELE }

    private var wideInfo: androidx.camera.core.CameraInfo? = null
    private var teleInfo: androidx.camera.core.CameraInfo? = null
    private var lensesScanned = false
    private var lens = Lens.MAIN
    private var pendingZoom: Float? = null
    private var mainMinZoom = 1f
    private var mainMaxZoom = 1f

    private fun lensBase(l: Lens): Float = when (l) {
        Lens.MAIN -> 1f
        Lens.WIDE -> (wideInfo?.intrinsicZoomRatio ?: 0.5f).coerceAtMost(0.95f)
        Lens.TELE -> (teleInfo?.intrinsicZoomRatio ?: 5f).coerceAtLeast(1.5f)
    }

    /** Multiplier from this camera's zoom ratio to the main camera's 1x. */
    private fun zoomBase(): Float = lensBase(lens)

    private fun findLenses(provider: ProcessCameraProvider) {
        if (lensesScanned) return
        lensesScanned = true
        try {
            val backs = provider.availableCameraInfos.filter { it.lensFacing == CameraSelector.LENS_FACING_BACK }
            wideInfo = backs.filter { it.intrinsicZoomRatio < 0.9f }.minByOrNull { it.intrinsicZoomRatio }
            teleInfo = backs.filter { it.intrinsicZoomRatio > 1.8f }.maxByOrNull { it.intrinsicZoomRatio }
            Log.i(TAG, "Back cameras: ${backs.map { it.intrinsicZoomRatio }}")
        } catch (t: Throwable) {
            Log.w(TAG, "Could not list cameras", t)
        }
    }

    /** Which lens should serve this effective zoom. Main covers it when its own range does. */
    private fun lensFor(effective: Float): Lens {
        if (lensFacing != CameraSelector.LENS_FACING_BACK) return Lens.MAIN
        val wide = wideInfo
        val tele = teleInfo
        return when {
            effective < 0.99f && mainMinZoom >= 0.95f && wide != null -> Lens.WIDE
            tele != null && effective >= lensBase(Lens.TELE) - 0.05f &&
                (mainMaxZoom < lensBase(Lens.TELE) - 0.05f || lens == Lens.TELE) -> Lens.TELE
            else -> Lens.MAIN
        }
    }

    private fun goToZoom(effective: Float) {
        val cam = camera ?: return
        val target = lensFor(effective)
        if (target != lens) {
            lens = target
            pendingZoom = effective / lensBase(target)
            bindCamera()
            return
        }
        val z = cam.cameraInfo.zoomState.value
        val r = effective / zoomBase()
        if (z != null) releaseLockOnLensChange(z.zoomRatio * zoomBase(), effective)
        cam.cameraControl.setZoomRatio(if (z != null) r.coerceIn(z.minZoomRatio, z.maxZoomRatio) else r)
    }

    /**
     * Which physical camera an effective zoom uses: ultrawide below 1x, telephoto from its own
     * zoom (only where there is one), the main camera between. One logical camera can switch
     * between them while zooming, and each has its own aperture and focus.
     */
    private fun zoomBand(effective: Float): Int = when {
        effective < 0.99f -> 0
        teleInfo != null && effective >= lensBase(Lens.TELE) - 0.05f -> 2
        else -> 1
    }

    /** A zoom onto another physical camera ends the AE/AF lock, like a lens change. */
    private fun releaseLockOnLensChange(from: Float, to: Float) {
        if ((meterLock != null || lockPending) && zoomBand(from) != zoomBand(to)) releaseLock()
    }

    private fun setupZoomChips() {
        zoomChips.removeAllViews()
        val cam = camera ?: return
        val state = cam.cameraInfo.zoomState.value
        val min = state?.minZoomRatio ?: 1f
        val max = state?.maxZoomRatio ?: 1f
        if (lens == Lens.MAIN) { mainMinZoom = min; mainMaxZoom = max }
        val back = lensFacing == CameraSelector.LENS_FACING_BACK
        val wideStop: Float? = when {
            !back -> null
            mainMinZoom < 0.95f -> mainMinZoom
            wideInfo != null -> lensBase(Lens.WIDE)
            else -> null
        }
        val teleStop: Float? = when {
            !back -> null
            teleInfo != null -> lensBase(Lens.TELE)
            mainMaxZoom >= 4.95f -> 5f
            else -> null
        }
        val maxEffective = maxOf(mainMaxZoom, teleStop ?: 0f, max * zoomBase())
        val stops = listOfNotNull(
            wideStop, 1f, 2f.takeIf { it <= maxEffective + 0.01f }, teleStop,
        ).distinct().sorted()
        Log.i(TAG, "Zoom range $min..$max lens=$lens stops=$stops")
        for (stop in stops) {
            val tv = TextView(this).apply {
                tag = stop
                textSize = 13f
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                    marginStart = dp(2); marginEnd = dp(2)
                }
                rotation = iconDegrees
                setOnClickListener { tap(it); goToZoom(stop) }
            }
            zoomChips.addView(tv)
        }
        zoomChips.visibility = if (stops.size > 1 && activeLens() == null) View.VISIBLE else View.GONE
        cam.cameraInfo.zoomState.removeObservers(this)
        cam.cameraInfo.zoomState.observe(this) { z ->
            // The range can arrive a moment after binding; rebuild chips if it changed.
            if (abs(z.minZoomRatio - min) > 0.01f || abs(z.maxZoomRatio - max) > 0.01f) {
                setupZoomChips()
            } else {
                updateZoomChips(z.zoomRatio * zoomBase())
            }
        }
        pendingZoom?.let { r ->
            pendingZoom = null
            cam.cameraControl.setZoomRatio(r.coerceIn(min, max))
        }
    }

    private fun updateZoomChips(ratio: Float) {
        // The active chip is the highest stop at or below the current zoom, like the stock app.
        var active: TextView? = null
        for (i in 0 until zoomChips.childCount) {
            val tv = zoomChips.getChildAt(i) as TextView
            if (ratio + 0.02f >= tv.tag as Float) active = tv
        }
        if (active == null && zoomChips.childCount > 0) active = zoomChips.getChildAt(0) as TextView
        for (i in 0 until zoomChips.childCount) {
            val tv = zoomChips.getChildAt(i) as TextView
            val stop = tv.tag as Float
            val isActive = tv === active
            if (isActive && tv.background == null) {
                // The chosen chip settles in with a small pop.
                tv.scaleX = 0.85f; tv.scaleY = 0.85f
                tv.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
            }
            tv.text = if (isActive) formatZoom(ratio) + "×" else formatZoom(stop)
            tv.setTextColor(if (isActive) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
            tv.background = if (isActive)
                ContextCompat.getDrawable(this, R.drawable.bg_chip_selected) else null
        }
    }

    private fun formatZoom(r: Float): String {
        val rounded = (r * 10).roundToInt() / 10f
        return when {
            rounded < 1f -> String.format(Locale.US, "%.1f", rounded).removePrefix("0")
            rounded == rounded.toInt().toFloat() -> rounded.toInt().toString()
            else -> String.format(Locale.US, "%.1f", rounded)
        }
    }

    // ---------------------------------------------------------------- gestures

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val cam = camera ?: return false
                if (activeLens() != null) return true // the lens style fixes the framing
                val z = cam.cameraInfo.zoomState.value ?: return false
                val effective = z.zoomRatio * zoomBase() * detector.scaleFactor
                val target = lensFor(effective)
                if (target != lens) {
                    // Hop lenses at their natural zoom, then keep pinching from there.
                    goToZoom(if (target == Lens.MAIN) (if (lens == Lens.WIDE) 1f else lensBase(Lens.TELE) * 0.98f) else effective)
                    return true
                }
                val next = (effective / zoomBase()).coerceIn(z.minZoomRatio, z.maxZoomRatio)
                releaseLockOnLensChange(z.zoomRatio * zoomBase(), next * zoomBase())
                cam.cameraControl.setZoomRatio(next)
                return true
            }
        })
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                // A tap on the viewfinder first closes whatever menu is open, like the stock app.
                val panel = findViewById<View>(R.id.quickPanel)
                if (lookPicker.visibility == View.VISIBLE || wbPicker.visibility == View.VISIBLE || lensBar.visibility == View.VISIBLE || panel.visibility == View.VISIBLE) {
                    closePickers()
                    if (panel.visibility == View.VISIBLE) {
                        panel.visibility = View.GONE
                        findViewById<View>(R.id.btnMore).animate().rotation(0f).setDuration(180).start()
                    }
                    return true
                }
                // A tap ends an AE/AF lock and focuses and meters at the new point, like the Pixel.
                focusAt(e.x, e.y)
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                lockAt(e.x, e.y)
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (abs(vx) < abs(vy) * 1.5f || abs(vx) < 800) return false
                val next = mode.ordinal + if (vx < 0) 1 else -1
                Mode.entries.getOrNull(next)?.let { setMode(it) }
                return true
            }
        })
        previewView.setOnTouchListener { _, ev ->
            scale.onTouchEvent(ev)
            if (!scale.isInProgress) gestures.onTouchEvent(ev)
            true
        }
    }

    /**
     * The focus and metering action for a point on the viewfinder: focus (and white balance) at
     * the point, exposure as the metering mode says: Matrix meters a box at the point, Spot a
     * small spot at the point, Centre-weighted the middle of the frame.
     */
    private fun pointAction(x: Float, y: Float): FocusMeteringAction.Builder {
        val f = previewView.meteringPointFactory
        val focus = f.createPoint(x, y, Metering.TAP_SIZE)
        val ae = when (metering) {
            Metering.MATRIX -> null
            Metering.SPOT -> f.createPoint(x, y, Metering.SPOT_SIZE)
            Metering.CENTRE -> f.createPoint(previewView.width / 2f, previewView.height / 2f, Metering.CENTRE_SIZE)
        }
        return if (ae == null) {
            FocusMeteringAction.Builder(focus, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE or FocusMeteringAction.FLAG_AWB)
        } else {
            FocusMeteringAction.Builder(focus, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AWB)
                .addPoint(ae, FocusMeteringAction.FLAG_AE)
        }.disableAutoCancel()
    }

    /**
     * What the camera meters on when nothing is tapped: the whole frame (Matrix, the phone's own
     * metering), the middle (Centre-weighted) or a spot in the middle (Spot). Focus goes back to
     * continuous auto focus.
     */
    private fun applyBaseMetering() {
        val cam = camera ?: return
        if (meterLock != null || lockPending) return
        meterResetJob?.cancel()
        focusPoint = null
        focusFromFace = false
        val f = previewView.meteringPointFactory
        val cx = previewView.width / 2f; val cy = previewView.height / 2f
        focusRing.spotAt(if (metering == Metering.SPOT) cx to cy else null)
        if (metering == Metering.MATRIX) {
            cam.cameraControl.cancelFocusAndMetering()
            return
        }
        val size = if (metering == Metering.SPOT) Metering.SPOT_SIZE else Metering.CENTRE_SIZE
        val action = FocusMeteringAction.Builder(f.createPoint(cx, cy, size), FocusMeteringAction.FLAG_AE).disableAutoCancel().build()
        // A camera that is still opening turns the request down: try again for a moment.
        meterResetJob = lifecycleScope.launch {
            repeat(8) {
                if (camera !== cam || meterLock != null || lockPending || focusPoint != null) return@launch
                val fut = cam.cameraControl.startFocusAndMetering(action)
                val t0 = android.os.SystemClock.elapsedRealtime()
                while (!fut.isDone && android.os.SystemClock.elapsedRealtime() - t0 < 1500) delay(30)
                val ok = fut.isDone && runCatching { fut.get() }.isSuccess
                if (ok || !fut.isDone) return@launch
                delay(300)
            }
            Log.w(TAG, "Metering (${metering.id}) not applied: the camera kept refusing")
        }
    }

    /** Back to the metering mode's own metering after [ms] (the tap's or face's hold). */
    private fun scheduleBaseMetering(ms: Long) {
        meterResetJob?.cancel()
        meterResetJob = lifecycleScope.launch {
            delay(ms)
            applyBaseMetering()
        }
    }

    /** A tap: focus and meter at the point for 5 s. Ends an AE/AF lock. */
    private fun focusAt(x: Float, y: Float) {
        val cam = camera ?: return
        releaseLock(rebase = false)
        cam.cameraControl.startFocusAndMetering(pointAction(x, y).build())
        scheduleBaseMetering(5000)
        focusPoint = Triple(x / previewView.width, y / previewView.height, android.os.SystemClock.elapsedRealtime())
        focusLocked = false
        focusFromFace = false
        focusRing.show(x, y, locked = false)
        focusRing.spotAt(if (metering == Metering.SPOT) x to y else null)
        resetExposure()
        showExposureBar()
    }

    // ---------------------------------------------------------------- AE/AF lock

    /** The long-press lock in force, or null. Read by the capture paths on the camera thread too. */
    @Volatile private var meterLock: ExposureLock? = null
    /** A long press is waiting for focus and exposure to settle before it locks them. */
    private var lockPending = false
    private var lockJob: Job? = null
    private var meterResetJob: Job? = null
    /** A flash frame needs the camera's own auto exposure (pre-flash metering); focus stays locked. */
    @Volatile private var lockSuspended = false
    /** The viewfinder's auto exposure state, from the preview frames. */
    @Volatile private var aeState: Int? = null
    private var metering = Metering.MATRIX

    /**
     * Long press: focus and meter at the point, wait for both to settle, then hold them while
     * the picture is reframed (Pixel-style AE/AF lock). The brightness dial still works on top;
     * a tap elsewhere, a mode change, a lens change or a new metering mode ends it.
     */
    private fun lockAt(x: Float, y: Float) {
        val cam = camera ?: return
        if (busy) return // never change the exposure in the middle of a burst
        releaseLock(rebase = false)
        meterResetJob?.cancel()
        resetExposure()
        lockPending = true
        focusPoint = Triple(x / previewView.width, y / previewView.height, android.os.SystemClock.elapsedRealtime())
        focusLocked = true
        focusFromFace = false
        focusRing.show(x, y, locked = false)
        focusRing.spotAt(if (metering == Metering.SPOT) x to y else null)
        previewView.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        val future = cam.cameraControl.startFocusAndMetering(pointAction(x, y).build())
        showExposureBar()
        lockJob = lifecycleScope.launch {
            // Focus first (at most 2 s), then a few frames for the exposure to settle on the point.
            val t0 = android.os.SystemClock.elapsedRealtime()
            while (!future.isDone && android.os.SystemClock.elapsedRealtime() - t0 < 2000) delay(30)
            delay(200)
            val t1 = android.os.SystemClock.elapsedRealtime()
            while (android.os.SystemClock.elapsedRealtime() - t1 < 1000) {
                val st = aeState
                if (st == CaptureResult.CONTROL_AE_STATE_CONVERGED || st == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ||
                    st == CaptureResult.CONTROL_AE_STATE_LOCKED) break
                delay(30)
            }
            val settled = lastSettled
            lockPending = false
            if (camera !== cam) { focusLocked = false; return@launch }
            val lock = makeLock(cam, settled, x / previewView.width, y / previewView.height)
            meterLock = lock
            Log.i(TAG, "AE/AF lock: ${lock.describe(0.0)} (${metering.id})")
            // Without manual focus, CameraX's focus hold at the press stays (it never auto-cancels).
            useNeutralTonemap()
            focusRing.show(x, y, locked = true)
            showLockBadge()
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun makeLock(cam: Camera, settled: MaxResCapture.Settled?, u: Float, v: Float): ExposureLock {
        val info = Camera2CameraInfo.from(cam.cameraInfo)
        val caps = info.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val manual = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps
        val isoR = info.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val expR = info.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val minFocus = info.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val t = settled?.exposureNs
        val iso = settled?.iso
        val manualExposure = manual && t != null && iso != null && isoR != null && expR != null
        val focus = settled?.focusDioptres
        return ExposureLock(
            exposureNs = t ?: 0L, iso = iso ?: 0,
            focusDioptres = focus,
            manualExposure = manualExposure,
            // Fixed-focus cameras (minimum focus distance 0) have nothing to lock.
            manualFocus = manual && focus != null && minFocus > 0f,
            isoMin = isoR?.lower ?: 0, isoMax = isoR?.upper ?: 0,
            timeMinNs = expR?.lower ?: 0L, timeMaxNs = expR?.upper ?: 0L,
            flashRequired = aeFlashRequired,
            u = u, v = v,
        )
    }

    /**
     * The lock's part of the camera's capture options (the preview and every photo frame): the
     * held exposure with the dial on top, and the held focus distance. Nothing while a Night or
     * low-ISO plan sets its own exposure (it starts from the locked one), and no exposure part
     * while a flash frame runs its pre-flash.
     */
    @OptIn(ExperimentalCamera2Interop::class)
    private fun addLockOptions(options: CaptureRequestOptions.Builder) {
        val lk = meterLock ?: return
        if (lk.manualFocus && lk.focusDioptres != null) {
            options.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            options.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, lk.focusDioptres)
        }
        if (lockSuspended || manualNight != null) return
        if (lk.manualExposure) {
            val (t, iso) = lk.at(evShown)
            options.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            options.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, t)
            options.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, iso)
            options.setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION, lk.frameDurationFor(t))
        } else {
            // The camera's own AE lock; exposure compensation (the dial) still applies on top.
            options.setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, true)
        }
    }

    /** Ends the AE/AF lock. [rebase]: go back to the metering mode's own metering. */
    private fun releaseLock(rebase: Boolean = true) {
        lockJob?.cancel()
        lockJob = null
        val had = meterLock != null || lockPending
        lockPending = false
        if (!had) return
        meterLock = null
        focusLocked = false
        lockBadge.visibility = View.GONE
        focusRing.hide()
        useNeutralTonemap()
        Log.i(TAG, "AE/AF lock released")
        if (rebase) applyBaseMetering()
    }

    /** For a flash frame: the camera's auto exposure runs the pre-flash; focus stays locked. */
    private suspend fun suspendLockForFlash() {
        if (meterLock == null || lockSuspended) return
        lockSuspended = true
        withContext(Dispatchers.Main) { useNeutralTonemap() }
        delay(200)
    }

    private suspend fun resumeLockAfterFlash() {
        if (!lockSuspended) return
        lockSuspended = false
        withContext(Dispatchers.Main) { useNeutralTonemap() }
    }

    /** The gold "AE/AF LOCK" chip over the viewfinder while the lock holds. */
    private fun showLockBadge() {
        hintJob?.cancel()
        lockBadge.text = getString(R.string.locked)
        lockBadge.setBackgroundResource(R.drawable.bg_chip_selected)
        lockBadge.setTextColor(0xFF000000.toInt())
        lockBadge.alpha = 1f
        lockBadge.visibility = View.VISIBLE
    }

    private var hintJob: Job? = null

    /** A short note in the same place as the lock chip (e.g. the new metering mode), then gone. */
    private fun showHint(text: String) {
        if (meterLock != null) return
        hintJob?.cancel()
        lockBadge.text = text
        lockBadge.setBackgroundResource(R.drawable.bg_chip)
        lockBadge.setTextColor(getColor(R.color.fg))
        lockBadge.alpha = 1f
        lockBadge.visibility = View.VISIBLE
        hintJob = lifecycleScope.launch {
            delay(1400)
            lockBadge.animate().alpha(0f).setDuration(250).withEndAction {
                if (meterLock == null) { lockBadge.visibility = View.GONE; lockBadge.alpha = 1f }
            }.start()
        }
    }

    private fun setMetering(m: Metering) {
        metering = m
        prefs.edit().putString("metering", m.id).apply()
        updateMeterButton()
        releaseLock(rebase = false)
        applyBaseMetering()
        showHint(m.label)
    }

    private fun updateMeterButton() {
        btnMeter.setImageResource(
            when (metering) {
                Metering.MATRIX -> R.drawable.ic_meter_matrix
                Metering.CENTRE -> R.drawable.ic_meter_centre
                Metering.SPOT -> R.drawable.ic_meter_spot
            }
        )
        btnMeter.contentDescription = metering.label
        markOn(btnMeter, metering != Metering.MATRIX)
    }

    /**
     * The photo should follow the camera's metering (Spot, Centre-weighted, a tap or the lock):
     * the RAW develop then matches the viewfinder's brightness instead of choosing its own.
     */
    private fun meteringDirected(): Boolean {
        if (meterLock != null || metering != Metering.MATRIX) return true
        val (_, _, at) = focusPoint ?: return false
        return !focusFromFace && android.os.SystemClock.elapsedRealtime() - at < 5500
    }

    /** Tests: the lock in force, the metering mode. */
    fun meterLockForTests(): ExposureLock? = meterLock
    fun meteringForTests(): Metering = metering
    /** Tests: the brightness dial set to [v] stops, as if turned by hand. */
    fun setEvForTests(v: Double) = setEv(v)

    // ---------------------------------------------------------------- exposure

    /** The dial shows brightness (true) or the aperture. */
    private var dialEv = false
    /** The dial went to brightness by itself after a viewfinder tap, and goes back to the aperture after a pause. */
    private var dialEvTemporary = false

    private fun setupExposure() {
        btnDialMode.setOnClickListener {
            dialEv = !dialEv
            dialEvTemporary = false
            hideExposureJob?.cancel()
            tap(it)
            crossfadeDial { updateApertureWheel() }
        }
        btnEvReset.setOnClickListener {
            setEv(0.0)
            tap(it)
            if (dialEv || !lensAllowed()) showEvDial()
        }
    }

    /** A quick fade of the dial while it changes what it sets. */
    private fun crossfadeDial(change: () -> Unit) {
        apertureWheel.animate().cancel()
        apertureWheel.animate().alpha(0f).setDuration(90).withEndAction {
            change()
            apertureWheel.animate().alpha(1f).setDuration(140).start()
        }.start()
    }

    /** Brightness stops on the dial: thirds of a stop, at most ±3, within what the camera offers. */
    private fun showEvDial() {
        val st = camera?.cameraInfo?.exposureState
        apertureWheel.dimmed = false
        if (st == null || !st.isExposureCompensationSupported) {
            apertureWheel.setStops(emptyList(), 0.0)
            return
        }
        val step = st.exposureCompensationStep.toDouble()
        val lo = maxOf(st.exposureCompensationRange.lower * step, -3.0)
        val hi = minOf(st.exposureCompensationRange.upper * step, 3.0)
        val stops = (kotlin.math.ceil(lo * 3 - 1e-6).toInt()..kotlin.math.floor(hi * 3 + 1e-6).toInt()).map { it / 3.0 }
        apertureWheel.labelFor = { v -> if (kotlin.math.abs(v - Math.round(v)) < 1e-6) ApertureWheel.evLabel(v) else null }
        apertureWheel.selectedLabel = { ApertureWheel.evLabel(it) }
        apertureWheel.setStops(stops, evShown, spacingDp = 22f)
        apertureWheel.onTouched = { keepEvDial() }
        apertureWheel.onChange = { v -> setEv(v); keepEvDial() }
    }

    private fun setEv(v: Double) {
        val st = camera?.cameraInfo?.exposureState ?: return
        if (!st.isExposureCompensationSupported) return
        val step = st.exposureCompensationStep.toDouble()
        val index = Math.round(v / step).toInt().coerceIn(st.exposureCompensationRange.lower, st.exposureCompensationRange.upper)
        camera?.cameraControl?.setExposureCompensationIndex(index)
        evShown = index * step
        updateEvReset()
        // Locked: the dial moves the held exposure (manual exposure ignores compensation).
        if (meterLock?.manualExposure == true) useNeutralTonemap()
    }

    /** The brightness set on the dial (stops), as last asked for. */
    private var evShown = 0.0

    /** The small readout right of the dial: the brightness when it isn't 0 (tap it for 0). */
    private fun updateEvReset() {
        val ev = evShown
        val show = kotlin.math.abs(ev) > 1e-3
        btnEvReset.text = if (show) ApertureWheel.evLabel(ev) else ""
        btnEvReset.visibility = if (show) View.VISIBLE else View.INVISIBLE
        val sun = if (show && !(dialEv || !lensAllowed())) R.drawable.ic_sun else 0
        btnEvReset.setCompoundDrawablesRelativeWithIntrinsicBounds(0, sun, 0, 0)
        btnEvReset.compoundDrawablePadding = 0
    }

    /** The brightness slider's setting in stops (0 when untouched or not offered). */
    /**
     * The viewfinder's brightness for a RAW photo, from the phone's own JPEG of a frame (it has the
     * same exposure and tone as the preview, the brightness slider included). [heldStops]: the frames
     * were shot that much darker to keep the highlights. Null when off or unreadable.
     */
    private fun viewfinderMeanLog(jpeg: ByteArray?, heldStops: Double, crop: Float = 1f): Double? {
        if (!Tuning.matchViewfinder || jpeg == null) return null
        return try {
            val small = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = 8 }) ?: return null
            // [crop]: the frame was shot wider than the viewfinder (high-res crop shots): measure its middle only.
            val w = (small.width / crop.coerceAtLeast(1f)).roundToInt().coerceIn(8, small.width)
            val h = (small.height / crop.coerceAtLeast(1f)).roundToInt().coerceIn(8, small.height)
            val px = IntArray(w * h)
            small.getPixels(px, 0, w, (small.width - w) / 2, (small.height - h) / 2, w, h)
            small.recycle()
            RawDeveloper.viewfinderMeanLog(px, w, h, heldStops)
        } catch (t: Throwable) { Log.w(TAG, "viewfinder brightness", t); null }
    }

    private fun userEv(): Double {
        val st = camera?.cameraInfo?.exposureState ?: return 0.0
        if (!st.isExposureCompensationSupported) return 0.0
        return st.exposureCompensationIndex * st.exposureCompensationStep.toDouble()
    }

    private fun resetExposure() {
        val cam = camera ?: return
        val state = cam.cameraInfo.exposureState
        if (!state.isExposureCompensationSupported) return
        cam.cameraControl.setExposureCompensationIndex(0)
        evShown = 0.0
        updateEvReset()
        if (meterLock?.manualExposure == true) useNeutralTonemap()
        if (dialEv || !lensAllowed()) showEvDial()
    }

    /**
     * After a tap on the viewfinder the dial sets the brightness (Darath: no slider over the photo).
     * If it was on the aperture it goes back there 4 s after the last touch.
     */
    private fun showExposureBar() {
        if (lensAllowed() && !dialEv) {
            dialEv = true
            dialEvTemporary = true
            crossfadeDial { updateApertureWheel() }
        }
        keepEvDial()
    }

    private fun keepEvDial() {
        hideExposureJob?.cancel()
        if (!dialEvTemporary) return
        hideExposureJob = lifecycleScope.launch {
            delay(4000)
            if (dialEvTemporary) {
                dialEv = false
                dialEvTemporary = false
                crossfadeDial { updateApertureWheel() }
            }
        }
    }

    // ---------------------------------------------------------------- capture

    private fun setupBottom() {
        shutter.setOnClickListener { onShutter() }
        findViewById<View>(R.id.btnSwitch).setOnClickListener {
            if (recording != null) return@setOnClickListener
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK)
                CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
            it.animate().rotationBy(180f).setDuration(250).start()
            lens = Lens.MAIN
            bindCamera()
        }
        thumbnail.setOnClickListener { openLast() }
    }

    private fun onShutter() {
        if (mode == Mode.VIDEO) {
            toggleRecording(); return
        }
        if (busy) {
            if (mode == Mode.PHOTO && timerSeconds == 0) { pendingShutter = true; shutterTick() }
            return
        }
        if (timerJob?.isActive == true) {
            timerJob?.cancel(); countdown.visibility = View.GONE; return
        }
        if (timerSeconds == 0) takePhoto()
        else timerJob = lifecycleScope.launch {
            countdown.visibility = View.VISIBLE
            for (s in timerSeconds downTo 1) {
                countdown.text = s.toString()
                delay(1000)
            }
            countdown.visibility = View.GONE
            takePhoto()
        }
    }

    // ---------------------------------------------------------------- RAW for film recipes

    private var rawNote: String? = null
    private var rawStatus = "off"

    @OptIn(ExperimentalCamera2Interop::class)
    private fun rawSupported(provider: ProcessCameraProvider, selector: CameraSelector): Boolean = try {
        val info = provider.getCameraInfo(selector)
        val ok = ImageCapture.OUTPUT_FORMAT_RAW_JPEG in ImageCapture.getImageCaptureCapabilities(info).supportedOutputFormats
        rawNote = if (ok) null else "This lens can't shoot RAW here, so recipes use the phone's JPEG."
        rawStatus = if (ok) "RAW+JPEG" else "RAW not offered by this lens"
        ok
    } catch (t: Throwable) {
        Log.w(TAG, "RAW support check failed", t)
        rawNote = "RAW isn't available, so recipes use the phone's JPEG."
        rawStatus = "RAW check failed: ${t.javaClass.simpleName}"
        false
    }

    /** Ask for the lens shading map, so the DNG carries the shading correction the raw needs. */
    @OptIn(ExperimentalCamera2Interop::class)
    private fun rawLensShading(builder: ImageCapture.Builder) {
        try {
            Camera2Interop.Extender(builder).setCaptureRequestOption(
                CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Lens shading map not requested", t)
        }
    }

    /** The lens style, aperture and focus for the photo about to be taken, if a lens is on. */
    private fun currentLensShot(): LensShot? {
        val st = activeLens() ?: plainStyle() ?: return null
        val (fx, fy) = focusPointInPhoto() ?: (null to null)
        return LensShot(st, if (st.isPlain) plainAperture else lensAperture, fx, fy, focusDioptres, facesInPhoto())
    }

    /** Faces seen in the last moment, as 0..1 boxes of the upright photo (for the lens-style blur). */
    private fun facesInPhoto(): List<FloatArray> {
        if (android.os.SystemClock.elapsedRealtime() - facesAt > 1500) return emptyList()
        val vw = previewView.width.toFloat(); val vh = previewView.height.toFloat()
        if (vw <= 0f || vh <= 0f) return emptyList()
        return faces.map { r ->
            val pts = listOf(r.left / vw to r.top / vh, r.right / vw to r.bottom / vh).map { (u, v) ->
                when (currentRotation) {
                    Surface.ROTATION_90 -> v to 1f - u
                    Surface.ROTATION_270 -> 1f - v to u
                    Surface.ROTATION_180 -> 1f - u to 1f - v
                    else -> u to v
                }
            }
            floatArrayOf(minOf(pts[0].first, pts[1].first), minOf(pts[0].second, pts[1].second),
                maxOf(pts[0].first, pts[1].first), maxOf(pts[0].second, pts[1].second))
        }
    }

    /**
     * Face tracking: show brackets round faces, and keep focus and exposure on the main face
     * unless the photographer tapped somewhere in the last few seconds (or locked focus).
     */
    private fun onFaces(found: List<android.graphics.RectF>) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (found.isEmpty()) {
            if (now - facesAt > 700) { faces = emptyList(); faceBoxes.clear() }
            return
        }
        val vw = previewView.width; val vh = previewView.height
        val main = FaceTracker.pick(found, vw, vh) ?: return
        faces = listOf(main) + found.filter { it !== main }
        facesAt = now
        faceBoxes.show(main, found.filter { it !== main })
        val tapActive = focusPoint?.let { (_, _, at) -> !focusFromFace && (focusLocked || now - at < 5500) } ?: false
        if (tapActive || busy || meterLock != null || lockPending) return
        val last = lastFaceFocus
        val moved = last == null || kotlin.math.hypot(main.centerX() - last.centerX(), main.centerY() - last.centerY()) > 0.06f * maxOf(vw, vh) ||
            kotlin.math.abs(main.width() - last.width()) > 0.25f * last.width()
        if (!moved && now - lastFaceFocusAt < 2500) {
            focusPoint = Triple(main.centerX() / vw, main.centerY() / vh, now)
            return
        }
        val cam = camera ?: return
        val factory = previewView.meteringPointFactory
        // Meter on the face itself (a point sized to the face), focus on its middle.
        val size = (maxOf(main.width(), main.height()) / maxOf(vw, vh)).coerceIn(0.05f, 0.3f)
        val point = factory.createPoint(main.centerX(), main.centerY(), size)
        // Matrix meters on the face; Centre-weighted and Spot keep their own metering (the face only gets focus).
        val builder = if (metering == Metering.MATRIX) {
            FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
        } else {
            val cx = previewView.width / 2f; val cy = previewView.height / 2f
            FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF).addPoint(
                factory.createPoint(cx, cy, if (metering == Metering.SPOT) Metering.SPOT_SIZE else Metering.CENTRE_SIZE),
                FocusMeteringAction.FLAG_AE,
            )
        }
        cam.cameraControl.startFocusAndMetering(builder.disableAutoCancel().build())
        scheduleBaseMetering(3000)
        focusPoint = Triple(main.centerX() / vw, main.centerY() / vh, now)
        focusFromFace = true
        focusLocked = false
        lastFaceFocus = android.graphics.RectF(main)
        lastFaceFocusAt = now
    }


    private fun lensDepthWarning(lensShot: LensShot?) {
        if (lensShot != null && DepthEstimator.status.startsWith("FAILED")) {
            Toast.makeText(this, R.string.lens_no_depth, Toast.LENGTH_LONG).show()
        }
    }

    private fun takeRawPhoto(ic: ImageCapture, film: FilmLook) {
        val lensShot = currentLensShot()
        busy = true
        val shot = CaptureTimings.shutterPressed()
        val mirror = lensFacing == CameraSelector.LENS_FACING_FRONT
        val zoom = (camera?.cameraInfo?.zoomState?.value?.zoomRatio ?: 1f).toDouble()
        val keepDng = recipes.keepDng
        val dir = java.io.File(cacheDir, "raw").apply { mkdirs() }
        val stamp = System.currentTimeMillis()
        val dng = java.io.File(dir, "$stamp.dng")
        val jpg = java.io.File(dir, "$stamp.jpg")
        var saved = 0
        blink()
        ic.takePicture(
            ImageCapture.OutputFileOptions.Builder(dng).build(),
            ImageCapture.OutputFileOptions.Builder(jpg).build(),
            cameraExecutor,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    runOnUiThread {
                        if (++saved < 2) return@runOnUiThread
                        CaptureTimings.captured(shot)
                        busy = false
                        processing(+1)
                        ShotProcessing.scope.launch {
                            try {
                                val (uri, thumb) = try {
                                    if (zoom < 0.99) error("zoom below 1x")
                                    PhotoDeveloper.developRawAndSave(applicationContext, dng, jpg, film.recipe, zoom, mirror, keepDng, lensShot)
                                        .also { rawStatus = "RAW developed (last photo)" }
                                } catch (t: Throwable) {
                                    // The phone's JPEG is always there: fall back to the normal film path.
                                    Log.e(TAG, "RAW develop failed, using JPEG", t)
                                    rawStatus = "RAW develop failed: ${t.javaClass.simpleName}: ${t.message}"
                                    PhotoDeveloper.developAndSave(applicationContext, jpg.readBytes(), 0, mirror, film, lensShot)
                                }
                                lensDepthWarning(lensShot)
                                CaptureTimings.saved(shot, uri)
                                lastUri = uri
                                showThumb(thumb)
                            } catch (t: Throwable) {
                                Log.e(TAG, "Save failed", t)
                                Toast.makeText(applicationContext, "Couldn't save photo", Toast.LENGTH_SHORT).show()
                            } finally {
                                dng.delete(); jpg.delete()
                                processing(-1)
                            }
                        }
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    Log.e(TAG, "RAW capture failed", exception)
                    rawStatus = "RAW capture failed: ${exception.message}"
                    runOnUiThread {
                        busy = false
                        dng.delete(); jpg.delete()
                        Toast.makeText(applicationContext, "Capture failed", Toast.LENGTH_SHORT).show()
                    }
                }
            },
        )
    }

    private fun takePhoto() {
        val ic = imageCapture ?: return
        if (queueFull()) return
        ShotProcessing.shutterPressed(applicationContext)
        if (mode == Mode.NIGHT && !nightUsesExtension) {
            takeNightStack(ic)
            return
        }
        // Flash: one frame, metered by the phone's pre-flash, never merged with no-flash frames.
        if (flashWillFire() && !(look is FilmLook && ic.outputFormat == ImageCapture.OUTPUT_FORMAT_RAW_JPEG)) {
            takeFlashPhoto(ic)
            return
        }
        if (richActive()) {
            takeNightStack(ic, rich = true, photo = true)
            return
        }
        if (photoStackActive()) {
            takeNightStack(ic, photo = true)
            return
        }
        if (maxResActive()) {
            takeMaxResPhoto()
            return
        }
        if (superResActive()) {
            takeSuperResPhoto(ic)
            return
        }
        val film = look as? FilmLook
        if (film != null && ic.outputFormat == ImageCapture.OUTPUT_FORMAT_RAW_JPEG) {
            takeRawPhoto(ic, film)
            return
        }
        busy = true
        val shot = CaptureTimings.shutterPressed()
        val chosenLook = look
        val mirror = lensFacing == CameraSelector.LENS_FACING_FRONT
        val lensShot = currentLensShot()
        blink()
        // The phone's own night mode also takes a few seconds: show the same steady guide.
        val guideJob = if (mode == Mode.NIGHT) startNightGuideTimer() else null
        var arrived = false
        val curveLut1 = if (mode == Mode.PHOTO) photoToneLut() else null
        val fire = { ic.takePicture(cameraExecutor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                arrived = true
                runOnUiThread { guideJob?.cancel(); endNightGuide() }
                CaptureTimings.captured(shot)
                val rotation = image.imageInfo.rotationDegrees
                val bytes = try { jpegBytes(image) } finally { image.close() }
                // Ready for the next shot while this one is developed and saved.
                runOnUiThread { busy = false }
                processing(+1)
                ShotProcessing.scope.launch {
                    try {
                        val (uri, thumb) = PhotoDeveloper.developAndSave(
                            applicationContext, bytes, rotation, mirror, chosenLook, lensShot,
                            popSigma = Tuning.night.popSigmaSingle, toneLut = curveLut1,
                        )
                        lensDepthWarning(lensShot)
                        CaptureTimings.saved(shot, uri)
                        lastUri = uri
                        showThumb(thumb)
                    } catch (t: Throwable) {
                        Log.e(TAG, "Save failed", t)
                        Toast.makeText(applicationContext, "Couldn't save photo", Toast.LENGTH_SHORT).show()
                    } finally {
                        processing(-1)
                    }
                }
            }

            override fun onError(exception: ImageCaptureException) {
                arrived = true
                Log.e(TAG, "Capture failed", exception)
                runOnUiThread {
                    guideJob?.cancel(); endNightGuide()
                    busy = false
                    Toast.makeText(applicationContext, "Capture failed", Toast.LENGTH_SHORT).show()
                }
            }
        }) }
        // Never leave the shutter locked on a frame that isn't coming (the phone's night mode takes longer).
        lifecycleScope.launch {
            delay(if (mode == Mode.NIGHT) 20_000L else FRAME_TIMEOUT_MS + 2_000L)
            if (!arrived && busy) {
                guideJob?.cancel(); endNightGuide()
                busy = false
                recoverFromStuckCapture(0)
                Toast.makeText(applicationContext, "Capture failed", Toast.LENGTH_SHORT).show()
            }
        }
        // Photo: lowest ISO the hand allows (longer exposure instead of gain), so no grain.
        if (mode == Mode.PHOTO) lifecycleScope.launch {
            planLowIsoExposure()?.let { Log.i(TAG, "Photo exposure: $it"); motionStatus = it; delay(settleMs()) }
            fire()
        } else fire()
    }

    /**
     * Will this shot use the flash? On, or Auto when the viewfinder's exposure asks for it.
     * Flash shots must not go through the low-ISO plan or a merge: manual exposure (AE off)
     * skips the pre-flash metering, so the flash fires on top of a full ambient exposure, and
     * merging adds no-flash frames on top of that. Both wash the picture out.
     */
    private fun flashWillFire(): Boolean =
        mode == Mode.PHOTO && hasFlash() &&
            (flashMode == ImageCapture.FLASH_MODE_ON || (flashMode == ImageCapture.FLASH_MODE_AUTO && (meterLock?.flashRequired ?: aeFlashRequired)))

    private fun hasFlash() = camera?.cameraInfo?.hasFlashUnit() == true || fakeFlashUnitForTests

    /** What the last flash shot did, for the info screen. */
    private var flashStatus = "no flash shot yet"

    /**
     * One flash frame with the camera's own auto exposure, so it runs the pre-flash and sets the
     * flash power and shutter together, like the stock app. Then [FlashTone] (black point and an
     * S-curve) and the chosen look. RAW-bound sessions take RAW+JPEG and keep only the JPEG.
     */
    private fun takeFlashPhoto(ic: ImageCapture) {
        busy = true
        val shot = CaptureTimings.shutterPressed()
        val chosenLook = look
        val mirror = lensFacing == CameraSelector.LENS_FACING_FRONT
        val lensShot = currentLensShot()
        blink()
        ShotProcessing.scope.launch {
            try {
                // A manual exposure left over would switch auto exposure (and the pre-flash) off.
                if (manualNight != null) {
                    manualNight = null
                    useNeutralTonemap()
                    delay(150)
                }
                val zs = camera?.cameraInfo?.zoomState?.value
                val rawCrop = when {
                    zs == null -> 1f
                    lens == Lens.MAIN -> zs.zoomRatio / (1f / zoomBase()).coerceAtLeast(zs.minZoomRatio)
                    else -> zs.zoomRatio.coerceAtLeast(1f)
                }
                if (ic.outputFormat == ImageCapture.OUTPUT_FORMAT_RAW_JPEG && Tuning.flashFusion.ambientFrames > 0) {
                    takeFusedFlash(ic, shot, chosenLook, mirror, lensShot, rawCrop)
                    return@launch
                }
                // AE/AF lock: the flash frame needs the camera's pre-flash metering; focus stays locked.
                suspendLockForFlash()
                val (bytes, rot) = if (ic.outputFormat == ImageCapture.OUTPUT_FORMAT_RAW_JPEG) {
                    val dir = java.io.File(cacheDir, "flash").apply { mkdirs() }
                    val dng = java.io.File(dir, "$shot.dng"); val jpg = java.io.File(dir, "$shot.jpg")
                    try {
                        withFrameTimeout { captureRawPair(ic, dng, jpg) } ?: run { recoverFromStuckCapture(0); error("flash frame never arrived") }
                        jpg.readBytes() to 0
                    } finally { dng.delete(); jpg.delete() }
                } else withFrameTimeout { captureJpeg(ic) } ?: run { recoverFromStuckCapture(0); error("flash frame never arrived") }
                resumeLockAfterFlash()
                CaptureTimings.captured(shot)
                busy = false
                processing(+1)
                try {
                    val (uri, thumb) = PhotoDeveloper.developAndSave(
                        applicationContext, bytes, rot, mirror, chosenLook, lensShot, flash = true,
                        popSigma = Tuning.night.popSigmaFlash, denoise = true,
                    )
                    flashStatus = "single flash frame, auto exposure, denoised + flash tone (last photo)"
                    lensDepthWarning(lensShot)
                    CaptureTimings.saved(shot, uri)
                    lastUri = uri
                    showThumb(thumb)
                } finally {
                    processing(-1)
                }
            } catch (t: Throwable) {
                resumeLockAfterFlash()
                Log.e(TAG, "Flash capture failed", t)
                flashStatus = "flash shot failed: ${t.javaClass.simpleName}: ${t.message}"
                busy = false
                Toast.makeText(applicationContext, "Capture failed", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * A full-sensor photo: hand the camera to MaxResCapture for one frame, then take it back.
     * The viewfinder pauses for a moment, like the stock app's 50 MP mode.
     */
    private fun takeMaxResPhoto() {
        val support = maxRes ?: return
        val provider = cameraProvider ?: return
        busy = true
        val shot = CaptureTimings.shutterPressed()
        val chosenLook = look
        val settled = lastSettled
        val neutral = tonemapStatus.startsWith("neutral")
        val deviceDeg = when (currentRotation) {
            Surface.ROTATION_270 -> 90; Surface.ROTATION_180 -> 180; Surface.ROTATION_90 -> 270; else -> 0
        }
        val rotation = (support.sensorOrientation + deviceDeg) % 360
        blink()
        countdown.textSize = 22f
        countdown.text = "${(support.size.width.toLong() * support.size.height / 1_000_000.0).roundToInt()} MP…"
        countdown.visibility = View.VISIBLE
        ShotProcessing.scope.launch {
            provider.unbindAll()
            try {
                val bytes = MaxResCapture.capture(applicationContext, support, settled, neutral)
                CaptureTimings.captured(shot)
                countdown.visibility = View.GONE
                countdown.textSize = 96f
                bindCamera(keepLock = true)
                busy = false
                val (uri, thumb) = PhotoDeveloper.developAndSave(
                    applicationContext, bytes, rotation, false, chosenLook, null,
                    popSigma = Tuning.night.popSigmaSingle, toneLut = photoToneLut(),
                )
                CaptureTimings.saved(shot, uri)
                lastUri = uri
                showThumb(thumb)
            } catch (t: Throwable) {
                Log.e(TAG, "Full-sensor capture failed", t)
                maxResReport += " | last shot failed: ${t.message}"
                countdown.visibility = View.GONE
                countdown.textSize = 96f
                bindCamera(keepLock = true)
                busy = false
                Toast.makeText(applicationContext, "50 MP shot failed: ${t.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** How long one high-res frame took last time, for the guide's countdown. */
    private var superFrameMs = 350L
    private var stabilisedPreview = false
    private var stabiliseKey = ""
    /** Kept for the life of the app, per setup: a failed stabilised bind costs a whole camera restart. */
    private var stabiliseFailed: Boolean
        get() = stabiliseKey in stabiliseFailedSetups
        set(v) { if (v) stabiliseFailedSetups.add(stabiliseKey) else stabiliseFailedSetups.remove(stabiliseKey) }

    /** High resolution from several handheld frames (see SuperRes). */
    private fun takeSuperResPhoto(ic: ImageCapture) {
        busy = true
        val shot = CaptureTimings.shutterPressed()
        val chosenLook = look
        val lensShot = currentLensShot()
        lensDepthWarning(lensShot)
        val evBias = userEv()
        val follow = Tuning.followMetering && meteringDirected()
        blink()
        // The same guide as Night: ring, countdown and the dot to keep centred while the frames are taken.
        val count = superFrames()
        showNightGuide()
        nightGuide.secondsLeft = ((count * superFrameMs + 999) / 1000).toInt().coerceAtLeast(1)
        countdown.textSize = 26f
        var restoreZoom: Float? = null
        var queued = false
        ShotProcessing.scope.launch {
            try {
                val frames = ArrayList<ByteArray>()
                val dngs = ArrayList<java.io.File>()
                val useRaw = rawStackBound && ic.outputFormat == ImageCapture.OUTPUT_FORMAT_RAW_JPEG
                val dir = java.io.File(java.io.File(cacheDir, "stack"), "sr_" + System.nanoTime()).apply { mkdirs() }
                var rotation = 0
                var scale = superScale()
                // Zoomed in (the 50mm lens style is a 2x crop of the main camera): the phone would hand us
                // digitally enlarged frames, and super-res on top of that only enlarges blur. Shoot the full
                // field instead and crop the merged picture to the same framing afterwards.
                val zs = cam0()?.cameraInfo?.zoomState?.value
                val ratio1x = (1f / zoomBase()).coerceAtLeast(zs?.minZoomRatio ?: 1f)
                val crop = if (zs != null && lens == Lens.MAIN) zs.zoomRatio / ratio1x else 1f
                val cropShot = crop > 1.05f
                // Cropping costs pixels: always build the finest grid then, so the crop keeps at least a standard photo's detail.
                if (cropShot) scale = maxOf(scale, SuperRes.SCALE.toFloat())
                if (cropShot) { restoreZoom = zs!!.zoomRatio; cam0()?.cameraControl?.setZoomRatio(ratio1x); delay(250) }
                // Short frames, so handshake doesn't smear them: about 1/(2 x focal length) seconds.
                val focalEq = mainEquivalentFocal() * crop.coerceAtLeast(1f)
                // People in view: 1/125 s at most, so they stay sharp.
                val peopleSeen = android.os.SystemClock.elapsedRealtime() - facesAt < 1500 && faces.isNotEmpty()
                val frameMs = (1000.0 / (2.0 * focalEq)).coerceIn(4.0, 20.0).let { if (peopleSeen) minOf(it, Tuning.night.lowIsoPeopleMs.toDouble()) else it }
                val holdStops = if (useRaw) highlightHoldStops() else 0.0
                planShortExposure(frameMs.toFloat(), 2.0.pow(-holdStops))?.let {
                    Log.i(TAG, "High-res exposure: $it"); delay(150)
                }
                val began = android.os.SystemClock.elapsedRealtime()
                var srStuck = false
                if (Tuning.night.burst) {
                    // Every frame requested at once: the camera takes them back to back while earlier
                    // ones are still being saved, so the burst is short and people barely move. The
                    // hand's natural tremor still shifts each frame by a fraction of a pixel, which is
                    // all super-resolution needs.
                    var done = 0
                    val tick = {
                        done++
                        shutter.progress = 0.5f * done / count
                        superFrameMs = (android.os.SystemClock.elapsedRealtime() - began) / done
                        nightGuide.progress = done.toFloat() / count
                        nightGuide.secondsLeft = (((count - done) * superFrameMs + 999) / 1000).toInt().coerceAtLeast(1)
                    }
                    if (useRaw) {
                        val files = (0 until count).map { k -> java.io.File(dir, "$k.dng") to java.io.File(dir, "$k.jpg") }
                        kotlinx.coroutines.coroutineScope {
                            files.map { (dng, jpg) -> async { captureRawPair(ic, dng, jpg); tick() } }.awaitAll()
                        }
                        for ((dng, jpg) in files) { frames.add(jpg.readBytes()); jpg.delete(); dngs += dng }
                    } else {
                        val shots = kotlinx.coroutines.coroutineScope {
                            (0 until count).map { async { captureJpeg(ic).also { tick() } } }.awaitAll()
                        }
                        rotation = shots.first().second
                        shots.forEach { frames.add(it.first) }
                    }
                    Log.i(TAG, "High-res burst of $count frames in ${android.os.SystemClock.elapsedRealtime() - began} ms")
                } else for (i in 0 until count) {
                    if (useRaw) {
                        val dng = java.io.File(dir, "${frames.size}.dng")
                        val jpg = java.io.File(dir, "${frames.size}.jpg")
                        val got = keepFramesSoFar(frames.size, need = 2) { withFrameTimeout { captureRawPair(ic, dng, jpg) } } ?: break
                        if (got.isTimeout) { srStuck = true; break }
                        frames.add(jpg.readBytes()); jpg.delete()
                        dngs += dng
                    } else {
                        val got = keepFramesSoFar(frames.size, need = 2) { withFrameTimeout { captureJpeg(ic) } } ?: break
                        val frame = got.value ?: run { srStuck = true; null } ?: break
                        if (frames.isEmpty()) rotation = frame.second
                        frames.add(frame.first)
                    }
                    shutter.progress = 0.5f * (i + 1) / count
                    superFrameMs = (android.os.SystemClock.elapsedRealtime() - began) / (i + 1)
                    nightGuide.progress = (i + 1f) / count
                    nightGuide.secondsLeft = (((count - i - 1) * superFrameMs + 999) / 1000).toInt().coerceAtLeast(1)
                }
                if (srStuck) recoverFromStuckCapture(frames.size)
                // Super-res needs at least two frames to work with.
                if (frames.size < 2) error("the camera returned ${frames.size} frames")
                CaptureTimings.captured(shot)
                endNightGuide()
                restoreZoom?.let { cam0()?.cameraControl?.setZoomRatio(it) }; restoreZoom = null
                // Ready for the next shot; the merge waits its turn in the background.
                shutterTick()
                countdown.visibility = View.GONE
                countdown.textSize = 96f
                shutter.progress = -1f
                busy = false
                processing(+1)
                queued = true
                val progress: (Float) -> Unit = { }
                stackLock.lock()
                var merged: android.graphics.Bitmap? = null
                try {
                if (useRaw) {
                    try {
                        val mosaic = RawSuperRes.merge(dngs, scale) { p -> progress(0.6f * p) }
                        rotation = RawStackDeveloper.turnOf(mosaic)
                        // Colour clean-up at 50 MP too (without it, shadow colour noise clipped at black lifted
                        // them magenta, Darath 2026-12-12), when the heap has room for its planes: about
                        // 3 bytes per mosaic pixel. Blocks are half the size there, so it blurs twice as far.
                        val px = mosaic.width.toLong() * mosaic.height
                        val big = px > 30_000_000L
                        System.gc()
                        val rt = Runtime.getRuntime()
                        val free = rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())
                        val chroma = !big || free > 3 * px + 64_000_000L
                        val dev = RawStackDeveloper.develop(
                            mosaic, softHighlights = false, chroma = chroma, evBias = evBias,
                            holdHighlights = holdStops > 0.0, chromaRadius = if (big) 4 else 2,
                            // Metered: match the viewfinder (the frames were shot at 1x for a crop: its middle).
                            maxMeanLog = if (follow) null else viewfinderMeanLog(frames.firstOrNull(), holdStops),
                            targetMeanLog = if (follow) viewfinderMeanLog(frames.firstOrNull(), holdStops, crop) else null,
                            sampleZoom = if (follow) crop.toDouble() else 1.0,
                        )
                        if (holdStops > 0.0) SuperRes.lastReport += "; highlights held ${"%.1f".format(holdStops)} stops"
                        if (big && !chroma) SuperRes.lastReport += "; no colour clean-up (memory)"
                        progress(0.9f)
                        SuperRes.sharpen(dev, Tuning.superRes.rawSharpenAmount)
                        val curve = photoToneLut()
                        // Whole-picture passes on up to 50 MP: off the main thread, or the viewfinder freezes.
                        withContext(Dispatchers.Default) {
                            ToneCurve.applyBitmap(dev, curve, Tuning.night.rawChroma)
                            ColourDepth.applyBitmap(dev)
                        }
                        merged = dev
                        stackStatus = "RAW super-res ${dev.width}x${dev.height} from ${dngs.size} frames"
                    } catch (t: Throwable) {
                        Log.e(TAG, "RAW super-res failed, using JPEGs", t)
                        stackStatus = "RAW super-res failed (${t.javaClass.simpleName}: ${t.message}); used JPEGs"
                        rotation = 0
                        System.gc()
                    } finally {
                        dir.deleteRecursively()
                    }
                }
                if (merged == null) merged = SuperRes.merge(frames, scale, progress)
                if (cropShot) {
                    // Same framing as the viewfinder; real detail only (no enlarging back up).
                    val full = merged!!
                    val cw = (full.width / crop).roundToInt(); val ch = (full.height / crop).roundToInt()
                    merged = withContext(Dispatchers.Default) { cropOnly(full, crop) }
                    SuperRes.lastReport += "; cropped ${"%.2f".format(crop)}x to ${cw}x$ch"
                }
                } finally {
                    stackLock.unlock()
                }
                val (uri, thumb) = PhotoDeveloper.developStackedAndSave(
                    applicationContext, merged!!, frames[0], rotation, false, chosenLook, lensShot,
                    popSigma = Tuning.night.popSigmaHiRes,
                )
                CaptureTimings.saved(shot, uri)
                lastUri = uri
                showThumb(thumb)
                if (queued) { processing(-1); queued = false }
            } catch (t: Throwable) {
                if (queued) { processing(-1); queued = false }
                Log.e(TAG, "High-res capture failed", t)
                endNightGuide()
                restoreZoom?.let { cam0()?.cameraControl?.setZoomRatio(it) }
                shutter.progress = -1f
                countdown.visibility = View.GONE
                countdown.textSize = 96f
                busy = false
                Toast.makeText(applicationContext, "High-res photo failed: ${t.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Night without the phone's own night mode: several frames, aligned and averaged. */
    /**
     * Night (3 s hold) and Rich (4 quick frames, Photo mode) share one merge. Rich shoots half a stop
     * darker to keep highlight colour, then lifts shadows gently and always uses Leica-style colour.
     */
    private fun takeNightStack(ic: ImageCapture, rich: Boolean = false, photo: Boolean = false) {
        busy = true
        // Quick Photo-mode stacks (plain Photo and Rich) vs Night's 3-second hold.
        val quick = rich || photo
        val shot = CaptureTimings.shutterPressed()
        val chosenLook = if (rich && look == Look.NATURAL) Look.CLASSIC else look
        val mirror = lensFacing == CameraSelector.LENS_FACING_FRONT
        val cam = camera
        val exposure = cam?.cameraInfo?.exposureState
        val priorIndex = exposure?.exposureCompensationIndex ?: 0
        // The RAW develop sets its own brightness, so the slider is passed on to it as stops.
        val evBias = userEv()
        // The photographer metered (Spot, Centre-weighted, a tap or the AE/AF lock): the photo follows it.
        val follow = Tuning.followMetering && meteringDirected()
        val hdr = !quick && nightHdr()
        // Lens style (plain Photo only): blur and character on top of the merged frame.
        val lensShot = if (photo) currentLensShot() else null
        lensDepthWarning(lensShot)
        // RAW frames always cover the whole sensor, whatever the zoom: crop the merge to the viewfinder's framing.
        val zs = cam?.cameraInfo?.zoomState?.value
        val rawCrop = when {
            zs == null -> 1f
            lens == Lens.MAIN -> zs.zoomRatio / (1f / zoomBase()).coerceAtLeast(zs.minZoomRatio)
            else -> zs.zoomRatio.coerceAtLeast(1f) // the ultrawide/tele camera's own full field is 1x
        }
        blink()
        if (photo) {
            // No message: a normal shot, just slightly longer.
        } else if (rich) {
            countdown.textSize = 26f
            countdown.text = getString(R.string.night_hold)
            countdown.visibility = View.VISIBLE
        } else {
            showNightGuide()
        }
        var manualPlan: String? = null
        var queued = false
        // Backlit Photo: shoot the RAW frames darker so the window keeps its detail (RAW only: the
        // phone's JPEG can't give the brightness back without lifting its noise too).
        val holdStops = if (photo && !rich && rawStackBound && ic.outputFormat == ImageCapture.OUTPUT_FORMAT_RAW_JPEG) highlightHoldStops() else 0.0
        ShotProcessing.scope.launch {
            try {
                if (!quick) {
                    manualPlan = planNightExposure(hdr)
                    Log.i(TAG, "Night exposure: ${manualPlan ?: "auto (+1 EV)"}")
                    if (manualPlan != null) delay(manualNight!!.first / 1_000_000 * 2 + 300)
                } else if (photo) {
                    planLowIsoExposure(2.0.pow(-holdStops))?.let { plan ->
                        Log.i(TAG, "Photo exposure: $plan")
                        motionStatus = plan
                        delay(settleMs())
                    }
                }
                // A stop brighter than usual; averaging the frames takes the extra noise back out.
                if (!photo && manualPlan == null && exposure != null && exposure.isExposureCompensationSupported) {
                    // HDR: a stop darker instead, so highlights keep detail; the merge lifts the shadows.
                    val stop = (1f / exposure.exposureCompensationStep.toFloat()).roundToInt()
                    val range = exposure.exposureCompensationRange
                    val ev = when { rich -> -(stop / 2).coerceAtLeast(1); hdr -> -stop; else -> stop }
                    cam!!.cameraControl.setExposureCompensationIndex((priorIndex + ev).coerceIn(range.lower, range.upper))
                    delay(if (rich) 300L else 500L)
                }
                // Hold still for about three seconds: keep taking frames until the time is up.
                val frames = ArrayList<ByteArray>()
                val dngs = ArrayList<java.io.File>()
                val useRaw = rawStackBound && ic.outputFormat == ImageCapture.OUTPUT_FORMAT_RAW_JPEG
                val dir = java.io.File(java.io.File(cacheDir, "stack"), shot.toString() + "_" + System.nanoTime()).apply { mkdirs() }
                var rotation = 0
                val start = android.os.SystemClock.elapsedRealtime()
                // When even the longest steady exposure needs some gain, merge more frames so it stays clean.
                val extra = manualNight?.let { (_, iso) -> lowIsoBase?.let { base -> when { iso > 8 * base -> 3; iso > 4 * base -> 2; iso > 2 * base -> 1; else -> 0 } } } ?: 0
                // A zoomed lens style uses only the middle of each frame, so it gets more frames to stay clean.
                val zoomExtra = if (rawCrop > 1.3f) Tuning.night.zoomExtraFrames else 0
                val holdExtra = if (holdStops > 0.0) Tuning.highlights.extraFrames else 0
                val maxFrames = when { photo && !rich -> Tuning.night.photoFrames + extra + zoomExtra + holdExtra; rich -> NightMerge.RICH_FRAMES + extra; else -> NightMerge.MAX_FRAMES }
                if (quick && useRaw && Tuning.night.burst) {
                    // Photo and Rich: ask for every frame at once. The camera queues them and takes
                    // them back to back while earlier ones are still being written, so the whole
                    // burst spans a fraction of a second and people don't move between frames.
                    val files = (0 until maxFrames).map { k -> java.io.File(dir, "$k.dng") to java.io.File(dir, "$k.jpg") }
                    var done = 0
                    kotlinx.coroutines.coroutineScope {
                        files.map { (dng, jpg) ->
                            async {
                                captureRawPair(ic, dng, jpg)
                                done++
                                shutter.progress = done.toFloat() / maxFrames
                            }
                        }.awaitAll()
                    }
                    for ((dng, jpg) in files) {
                        frames += jpg.readBytes()
                        jpg.delete()
                        dngs += dng
                    }
                    Log.i(TAG, "Burst of $maxFrames RAW frames in ${android.os.SystemClock.elapsedRealtime() - start} ms")
                }
                var stuck = false
                while (frames.size < maxFrames) {
                    val elapsed = android.os.SystemClock.elapsedRealtime() - start
                    if (!quick && elapsed >= NightMerge.HOLD_MS && frames.size >= NightMerge.MIN_FRAMES) break
                    if (useRaw) {
                        val dng = java.io.File(dir, "${frames.size}.dng")
                        val jpg = java.io.File(dir, "${frames.size}.jpg")
                        val got = keepFramesSoFar(frames.size) { withFrameTimeout { captureRawPair(ic, dng, jpg) } } ?: break
                        if (got.isTimeout) { stuck = true; break }
                        frames += jpg.readBytes()
                        jpg.delete()
                        dngs += dng
                    } else {
                        val got = keepFramesSoFar(frames.size) { withFrameTimeout { captureJpeg(ic) } } ?: break
                        val frame = got.value ?: run { stuck = true; null } ?: break
                        if (frames.isEmpty()) rotation = frame.second
                        frames += frame.first
                    }
                    val now = android.os.SystemClock.elapsedRealtime() - start
                    val left = ((NightMerge.HOLD_MS - now + 999) / 1000).coerceAtLeast(0)
                    if (!quick) {
                        nightGuide.secondsLeft = left.toInt().coerceAtLeast(1)
                        nightGuide.progress = (now.toFloat() / NightMerge.HOLD_MS).coerceIn(0f, 1f)
                    }
                    shutter.progress = if (quick) frames.size.toFloat() / maxFrames
                        else (now.toFloat() / NightMerge.HOLD_MS).coerceIn(0f, 1f)
                }
                if (stuck) recoverFromStuckCapture(frames.size)
                if (frames.isEmpty()) error("the camera returned no frames")
                CaptureTimings.captured(shot)
                endNightGuide()
                cam?.cameraControl?.setExposureCompensationIndex(priorIndex)
                shutterTick()
                // Ready for the next shot straight away; merges run one at a time in the background.
                shutter.progress = -1f
                busy = false
                processing(+1)
                queued = true
                val progress: (Float) -> Unit = { }
                val queuedAt = android.os.SystemClock.elapsedRealtime()
                stackLock.lock()
                CaptureTimings.stage(shot, "queue", android.os.SystemClock.elapsedRealtime() - queuedAt)
                var stacked: android.graphics.Bitmap? = null
                var early: kotlinx.coroutines.Deferred<LensRenderer.DepthMap?>? = null
                try {
                if (useRaw) {
                    try {
                        var t0 = android.os.SystemClock.elapsedRealtime()
                        fun lap(name: String) { val now = android.os.SystemClock.elapsedRealtime(); CaptureTimings.stage(shot, name, now - t0); t0 = now }
                        val (merged, eff) = RawMerge.merge(dngs) { p -> progress(0.55f * p) }
                        lap("merge")
                        dngs.forEach { it.delete() }
                        // Photo and Rich: never lighter than the viewfinder. Night stays brighter on purpose (dusk look).
                        // Metered Photo and Rich: the viewfinder's brightness. Metered Night keeps its own
                        // dark-scene brightness but never goes past the metered viewfinder plus a little
                        // (a lock on a lit window stays dark; following the viewfinder outright washed
                        // Night out, since the viewfinder lifts a dark scene to mid-grey).
                        // Not metered: the developer's own choice, never lighter than the viewfinder (Photo, Rich).
                        val vf = if (quick || follow) viewfinderMeanLog(frames.firstOrNull(), holdStops) else null
                        val target = if (follow && quick) vf else null
                        val cap = when {
                            target != null -> null
                            quick -> vf
                            follow -> vf?.plus(ln(2.0) * Tuning.nightMeteredLiftStops)
                            else -> null
                        }
                        val metered = follow && vf != null
                        var developed = RawStackDeveloper.develop(
                            merged, softHighlights = !quick, evBias = evBias, holdHighlights = holdStops > 0.0, maxMeanLog = cap,
                            targetMeanLog = target, sampleZoom = if (metered) rawCrop.toDouble() else 1.0, exactCap = metered && !quick,
                        )
                        lap("develop")
                        rotation = RawStackDeveloper.turnOf(merged)
                        // Crop now, enlarge after the finishing: denoise, pop and sharpening must see the
                        // real pixels. Enlarged first, the noise looked smooth to them, so it was sharpened
                        // into grain and the colour blotches grew into a pattern (Darath, 2026-12-08).
                        val fullW = developed.width; val fullH = developed.height
                        if (rawCrop > 1.05f) developed = withContext(Dispatchers.Default) { cropOnly(developed, rawCrop) }
                        // Lens shots: the depth model runs while the stack is finishing (the finish doesn't move anything).
                        if (lensShot != null) early = try {
                            val d = developed
                            withContext(Dispatchers.Default) { PhotoDeveloper.earlyDepth(applicationContext, d, frames[0], rotation, mirror) }
                        } catch (t: Throwable) { Log.w(TAG, "Early depth not started", t); null }
                        progress(0.7f)
                        val micro = Tuning.night.pop // every shot, Night too (cored by the noise left)
                        // Fusion lifts shadows; the stronger the curve, the less of it (Darath: moody, not washed out).
                        val fusion = when { rich -> Tuning.night.fusionRich; photo -> Tuning.night.fusionPhoto * (1f - toneCurve.shadowDepth()); else -> Tuning.night.fusionNight }
                        // S-curve on plain shots; a lens style brings its own rendering.
                        val curve = if (photo && !rich) photoToneLut() else null
                        stacked = NightMerge.finishBitmap(developed, eff, hdr, rich, micro, fusion, neural = !quick, toneLut = curve, rawChroma = Tuning.night.rawChroma) { p -> progress(0.7f + 0.3f * p) }
                        lap("finish")
                        if (stacked.width != fullW) stacked = withContext(Dispatchers.Default) { enlarge(stacked!!, fullW, fullH) }
                        stackStatus = "RAW merge of ${dngs.size} frames (${"%.1f".format(eff)} effective)" +
                            (if (rawCrop > 1.05f) ", cropped ${"%.2f".format(rawCrop)}x to the zoom" else "") +
                            (if (metered) ", brightness from the metering (${metering.id}${if (meterLock != null) ", AE/AF lock" else ""})" else "") +
                            (if (lensShot != null) ", ${lensShot.style.label}" else "")
                    } catch (t: Throwable) {
                        early?.cancel(); early = null
                        Log.e(TAG, "RAW merge failed, merging the JPEGs instead", t)
                        stackStatus = "RAW merge failed (${t.javaClass.simpleName}: ${t.message}); used JPEGs"
                        rotation = 0
                    } finally {
                        dir.deleteRecursively()
                    }
                }
                if (stacked == null) {
                    stacked = NightMerge.merge(frames, hdr, rich, progress)
                    if (!useRaw) stackStatus = "JPEG merge of ${frames.size} frames"
                }
                } finally {
                    stackLock.unlock()
                }
                val saveStart = android.os.SystemClock.elapsedRealtime()
                val (uri, thumb) = PhotoDeveloper.developStackedAndSave(
                    applicationContext, stacked!!, frames[0], rotation, mirror, chosenLook, lensShot, early = early
                )
                CaptureTimings.stage(shot, "look+lens+save", android.os.SystemClock.elapsedRealtime() - saveStart)
                CaptureTimings.saved(shot, uri)
                lastUri = uri
                showThumb(thumb)
                if (queued) { processing(-1); queued = false }
            } catch (t: Throwable) {
                if (queued) { processing(-1); queued = false }
                Log.e(TAG, "Night capture failed", t)
                endNightGuide()
                shutter.progress = -1f
                cam?.cameraControl?.setExposureCompensationIndex(priorIndex)
                countdown.visibility = View.GONE
                countdown.textSize = 96f
                busy = false
                Toast.makeText(applicationContext, if (rich) "Rich photo failed" else if (photo) "Photo failed" else "Night photo failed", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** Centre crop of a full-field RAW develop to the zoom the viewfinder showed (no enlarging). */
    private fun cropOnly(full: android.graphics.Bitmap, crop: Float): android.graphics.Bitmap {
        val cw = (full.width / crop).roundToInt().coerceIn(16, full.width)
        val ch = (full.height / crop).roundToInt().coerceIn(16, full.height)
        val cut = android.graphics.Bitmap.createBitmap(full, (full.width - cw) / 2, (full.height - ch) / 2, cw, ch)
        if (cut !== full) full.recycle()
        return cut
    }

    /** Back to the frame's size so a 12 MP photo stays 12 MP; smooth enlarging, after all the finishing. */
    private fun enlarge(bmp: android.graphics.Bitmap, w: Int, h: Int): android.graphics.Bitmap {
        val out = android.graphics.Bitmap.createScaledBitmap(bmp, w, h, true)
        if (out !== bmp) bmp.recycle()
        return out
    }

    private fun showNightGuide() {
        nightGuide.secondsLeft = (NightMerge.HOLD_MS / 1000).toInt()
        nightGuide.progress = 0f
        nightGuide.label = getString(R.string.night_hold)
        nightGuide.visibility = View.VISIBLE
        nightGuide.bringToFront()
        level.visibility = View.INVISIBLE
    }

    /** Countdown for captures whose length we don't control (the phone's night mode). */
    private fun startNightGuideTimer() = run {
        showNightGuide()
        lifecycleScope.launch {
            val start = android.os.SystemClock.elapsedRealtime()
            while (true) {
                val now = android.os.SystemClock.elapsedRealtime() - start
                val left = ((NightMerge.HOLD_MS - now + 999) / 1000).coerceAtLeast(1)
                nightGuide.secondsLeft = left.toInt()
                nightGuide.progress = (now.toFloat() / NightMerge.HOLD_MS).coerceIn(0f, 0.97f)
                delay(50)
            }
        }
    }

    private fun endNightGuide() {
        nightGuide.visibility = View.GONE
        level.visibility = View.VISIBLE
        if (manualNight != null) {
            manualNight = null
            useNeutralTonemap()
        }
    }

    /** One RAW+JPEG capture to files. */
    /**
     * One frame, or null when the camera doesn't deliver it in time. Darath saw shots stuck for
     * over a minute (2026-12-07); a frame that hasn't come after a few seconds isn't coming.
     */
    private suspend fun <T> withFrameTimeout(block: suspend () -> T): T? {
        val exposureMs = (manualNight?.first ?: 0L) / 1_000_000
        return kotlinx.coroutines.withTimeoutOrNull(FRAME_TIMEOUT_MS + 2 * exposureMs) { block() }
    }

    /** One frame's outcome: [value] null means it timed out. */
    private class FrameResult<T>(val value: T?) { val isTimeout get() = value == null }

    /**
     * Runs one frame capture. If the camera refuses it (for example Tono was left in the middle of
     * a Night hold) after [need] frames are already in, returns null so the shot is made from the
     * frames so far instead of being lost; with fewer, the error goes on to fail the shot.
     */
    private suspend fun <T> keepFramesSoFar(have: Int, need: Int = 1, frame: suspend () -> T?): FrameResult<T>? = try {
        FrameResult(frame())
    } catch (e: ImageCaptureException) {
        if (have < need) throw e
        Log.w(TAG, "Frame ${have + 1} failed (${e.message}); using the $have taken", e)
        null
    }

    /** A frame never came: log it, show it on the info screen and restart the camera so the next shot works. */
    private fun recoverFromStuckCapture(got: Int) {
        Log.w(TAG, "Camera stopped delivering frames after $got; rebinding")
        stuckStatus = "frames stopped after $got at ${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())}; camera restarted"
        bindCamera(keepLock = true)
    }
    private var stuckStatus = "none"

    /**
     * Flash the way current phones do it: a few RAW frames without flash for the room's own light
     * and colour, then one flash frame for clean detail, fused by [FlashFusion] (ambient lighting,
     * flash detail, no flat flash look, no grain). Falls back to the flash frame alone.
     */
    private suspend fun takeFusedFlash(ic: ImageCapture, shot: CaptureTimings.Shot, chosenLook: ColourLook, mirror: Boolean, lensShot: LensShot?, rawCrop: Float) {
        val dir = java.io.File(cacheDir, "flash/${shot.id}").apply { mkdirs() }
        try {
            val ambient = ArrayList<java.io.File>()
            // The room frames keep the AE/AF lock's exposure; the photo's room light follows it when metered.
            val follow = Tuning.followMetering && meteringDirected()
            var ambientJpeg: ByteArray? = null
            ic.flashMode = ImageCapture.FLASH_MODE_OFF
            try {
                for (k in 0 until Tuning.flashFusion.ambientFrames) {
                    val dng = java.io.File(dir, "a$k.dng"); val jpg = java.io.File(dir, "a$k.jpg")
                    withFrameTimeout { captureRawPair(ic, dng, jpg) } ?: break
                    if (ambientJpeg == null && follow) ambientJpeg = jpg.readBytes()
                    jpg.delete()
                    ambient += dng
                }
            } finally {
                ic.flashMode = flashMode
            }
            val roomTarget = if (follow) viewfinderMeanLog(ambientJpeg, 0.0) else null
            val fd = java.io.File(dir, "f.dng"); val fj = java.io.File(dir, "f.jpg")
            // The flash frame runs the camera's own pre-flash metering; focus stays locked.
            suspendLockForFlash()
            try {
                withFrameTimeout { captureRawPair(ic, fd, fj) } ?: run { recoverFromStuckCapture(0); error("flash frame never arrived") }
            } finally {
                resumeLockAfterFlash()
            }
            val exifJpeg = fj.readBytes()
            CaptureTimings.captured(shot)
            busy = false
            processing(+1)
            stackLock.lock()
            try {
                val flashRaw = withContext(Dispatchers.Default) { RawMerge.read(fd) }
                val rotation = RawStackDeveloper.turnOf(flashRaw)
                // The flash frame is exposed by the camera's own flash metering: show it as metered.
                var picture = RawStackDeveloper.develop(flashRaw, softHighlights = false, darkMaxStops = 0f)
                var frames = 1f
                var note = "flash frame alone"
                if (ambient.isNotEmpty()) {
                    try {
                        val (merged, eff) = RawMerge.merge(ambient)
                        val room = RawStackDeveloper.develop(
                            merged, softHighlights = true, darkMaxStops = Tuning.flashFusion.ambientDarkStops,
                            targetMeanLog = roomTarget, sampleZoom = if (roomTarget != null) rawCrop.toDouble() else 1.0,
                        )
                        if (room.width == picture.width && room.height == picture.height) {
                            val w = picture.width; val h = picture.height
                            val target = picture
                            val fused = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                                val a = IntArray(w * h); val f = IntArray(w * h)
                                room.getPixels(a, 0, w, 0, 0, w, h); room.recycle()
                                target.getPixels(f, 0, w, 0, 0, w, h)
                                val r = FlashFusion.fuse(a, f, w, h)
                                target.setPixels(r.argb, 0, w, 0, 0, w, h)
                                r
                            }
                            frames = eff
                            note = "fused with ${ambient.size} no-flash frames (${"%.1f".format(eff)} effective), " +
                                "shift ${fused.shiftX},${fused.shiftY}, room light used for ${(fused.ambientShare * 100).toInt()}%"
                        } else {
                            room.recycle()
                            note = "room frames had another size; flash frame alone"
                        }
                    } catch (t: Throwable) {
                        Log.w(TAG, "Flash fusion failed, flash frame alone", t)
                        note = "fusion failed (${t.javaClass.simpleName}); flash frame alone"
                    }
                }
                val fullW = picture.width; val fullH = picture.height
                if (rawCrop > 1.05f) picture = withContext(Dispatchers.Default) { cropOnly(picture, rawCrop) }
                var finished = NightMerge.finishBitmap(
                    picture, frames, hdr = false, rich = false, micro = Tuning.night.pop, fusion = 0f, neural = true,
                    toneLut = photoToneLut(), rawChroma = Tuning.night.rawChroma,
                )
                if (finished.width != fullW) finished = withContext(Dispatchers.Default) { enlarge(finished, fullW, fullH) }
                flashStatus = "RAW flash: $note (last photo)"
                val (uri, thumb) = PhotoDeveloper.developStackedAndSave(
                    applicationContext, finished, exifJpeg, rotation, mirror, chosenLook, lensShot,
                )
                lensDepthWarning(lensShot)
                CaptureTimings.saved(shot, uri)
                lastUri = uri
                showThumb(thumb)
            } finally {
                stackLock.unlock()
                processing(-1)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private suspend fun captureRawPair(ic: ImageCapture, dng: java.io.File, jpg: java.io.File) =
        kotlinx.coroutines.suspendCancellableCoroutine<Unit> { cont ->
            var saved = 0
            ic.takePicture(
                ImageCapture.OutputFileOptions.Builder(dng).build(),
                ImageCapture.OutputFileOptions.Builder(jpg).build(),
                cameraExecutor,
                object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                        synchronized(this) { if (++saved == 2) cont.resumeWith(Result.success(Unit)) }
                    }
                    override fun onError(exception: ImageCaptureException) {
                        if (cont.isActive) cont.resumeWith(Result.failure(exception))
                    }
                },
            )
        }

    private suspend fun captureJpeg(ic: ImageCapture): Pair<ByteArray, Int> =
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            ic.takePicture(cameraExecutor, object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val rot = image.imageInfo.rotationDegrees
                    val bytes = try { jpegBytes(image) } finally { image.close() }
                    cont.resumeWith(Result.success(bytes to rot))
                }

                override fun onError(exception: ImageCaptureException) {
                    cont.resumeWith(Result.failure(exception))
                }
            })
        }

    /**
     * The tapped focus point in the saved photo's own coordinates. The viewfinder stays
     * upright-portrait while the photo is turned to match how the phone is held. A tap only
     * counts while the camera is still holding focus there (locked, or within the 5 s hold).
     */
    private fun focusPointInPhoto(): Pair<Float, Float>? {
        val (u, v, at) = focusPoint ?: return null
        if (!focusLocked && android.os.SystemClock.elapsedRealtime() - at > 5500) return null
        return when (currentRotation) {
            Surface.ROTATION_90 -> v to 1f - u
            Surface.ROTATION_270 -> 1f - v to u
            Surface.ROTATION_180 -> 1f - u to 1f - v
            else -> u to v
        }
    }

    private fun jpegBytes(image: ImageProxy): ByteArray {
        val buffer = image.planes[0].buffer
        buffer.rewind()
        return ByteArray(buffer.remaining()).also { buffer.get(it) }
    }

    /** Pixel-style shutter feedback: a firm click you feel and a quick black flicker. */
    private fun blink() {
        shutterTick()
        shutterBlink.animate().cancel()
        shutterBlink.alpha = 1f
        shutterBlink.animate().alpha(0f).setStartDelay(40).setDuration(160).start()
        shutter.animate().scaleX(0.9f).scaleY(0.9f).setDuration(70).withEndAction {
            shutter.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
        }.start()
    }

    private fun shutterTick() {
        try {
            val vibrator = if (android.os.Build.VERSION.SDK_INT >= 31)
                getSystemService(android.os.VibratorManager::class.java).defaultVibrator
            else @Suppress("DEPRECATION") getSystemService(android.os.Vibrator::class.java)
            vibrator?.vibrate(
                android.os.VibrationEffect.createPredefined(android.os.VibrationEffect.EFFECT_HEAVY_CLICK)
            )
        } catch (_: Throwable) {
            shutter.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
        }
    }

    @SuppressLint("MissingPermission")
    private fun toggleRecording() {
        val active = recording
        if (active != null) {
            active.stop()
            recording = null
            return
        }
        val vc = videoCapture ?: return
        val name = "TONO_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val values = android.content.ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$name.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Tono")
        }
        val output = MediaStoreOutputOptions.Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(values)
            .build()
        var pending = vc.output.prepareRecording(this, output)
        if (hasMic()) pending = pending.withAudioEnabled()
        recording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    shutterTick()
                    // Like the stock app: no mode or camera switching mid-recording.
                    findViewById<View>(R.id.modeStrip).visibility = View.INVISIBLE
                    findViewById<View>(R.id.btnSwitch).visibility = View.INVISIBLE
                    shutter.style = ShutterButton.Style.RECORDING
                    recTime.visibility = View.VISIBLE
                    startRecordTicker()
                }
                is VideoRecordEvent.Finalize -> {
                    shutterTick()
                    findViewById<View>(R.id.modeStrip).visibility = View.VISIBLE
                    findViewById<View>(R.id.btnSwitch).visibility = View.VISIBLE
                    shutter.style = ShutterButton.Style.VIDEO
                    recTime.visibility = View.GONE
                    recordTicker?.cancel()
                    recording = null
                    if (!event.hasError()) {
                        lastUri = event.outputResults.outputUri
                        loadThumbFor(event.outputResults.outputUri)
                    } else {
                        Log.e(TAG, "Recording error ${event.error}", event.cause)
                    }
                }
                else -> {}
            }
        }
    }

    private fun startRecordTicker() {
        recordTicker?.cancel()
        val start = System.currentTimeMillis()
        recordTicker = lifecycleScope.launch {
            while (true) {
                val s = (System.currentTimeMillis() - start) / 1000
                recTime.text = String.format(Locale.US, "● %02d:%02d", s / 60, s % 60)
                delay(500)
            }
        }
    }

    // ---------------------------------------------------------------- gallery

    private fun showThumb(bmp: Bitmap) {
        thumbnail.setImageBitmap(bmp)
        thumbnail.clipToOutline = true
        thumbnail.scaleX = 0.6f; thumbnail.scaleY = 0.6f
        thumbnail.animate().scaleX(1f).scaleY(1f).setDuration(200).start()
    }

    private fun loadThumbFor(uri: Uri) {
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                try { contentResolver.loadThumbnail(uri, Size(240, 240), null) } catch (_: Exception) { null }
            }
            bmp?.let { showThumb(it) }
        }
    }

    private fun loadLatestThumbnail() {
        lifecycleScope.launch {
            val uri = withContext(Dispatchers.IO) {
                try {
                    contentResolver.query(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        arrayOf(MediaStore.Images.Media._ID),
                        "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?",
                        arrayOf("DCIM/Tono%"),
                        "${MediaStore.Images.Media.DATE_ADDED} DESC",
                    )?.use { c ->
                        if (c.moveToFirst()) ContentUris.withAppendedId(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0)
                        ) else null
                    }
                } catch (_: Exception) { null }
            }
            if (uri != null && lastUri == null) {
                lastUri = uri
                loadThumbFor(uri)
            }
        }
    }

    private fun openLast() {
        val uri = lastUri ?: return
        val type = contentResolver.getType(uri) ?: "image/*"
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, type)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try { startActivity(intent) } catch (_: Exception) {}
    }

    // ---------------------------------------------------------------- orientation

    private var currentRotation = Surface.ROTATION_0

    private fun setupOrientation() {
        val listener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val rotation = when (orientation) {
                    in 45 until 135 -> Surface.ROTATION_270
                    in 135 until 225 -> Surface.ROTATION_180
                    in 225 until 315 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                if (rotation == currentRotation) return
                currentRotation = rotation
                imageCapture?.targetRotation = rotation
                if (recording == null) videoCapture?.targetRotation = rotation
                rotateIcons(rotation)
            }
        }
        if (listener.canDetectOrientation()) listener.enable()
        lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
            override fun onDestroy(owner: androidx.lifecycle.LifecycleOwner) = listener.disable()
        })
    }

    /** Icons and short labels turn upright when the phone is held sideways (landscape). */
    private var iconDegrees = 0f

    private fun rotateIcons(rotation: Int) {
        val deg = when (rotation) {
            Surface.ROTATION_90 -> 90f
            Surface.ROTATION_180 -> 180f
            Surface.ROTATION_270 -> -90f
            else -> 0f
        }
        iconDegrees = deg
        val views = mutableListOf<View>(
            findViewById(R.id.btnSettings), btnFlash, btnTimer, findViewById(R.id.btnGrid), btnMeter, btnWb, btnRes,
            findViewById(R.id.btnCurve), findViewById(R.id.btnColour), btnHdr, btnRich,
            thumbnail, findViewById(R.id.btnSwitch), btnDialMode, btnEvReset,
        )
        for (i in 0 until zoomChips.childCount) views += zoomChips.getChildAt(i)
        views.forEach { it.animate().rotation(deg).setDuration(250).start() }
    }

    /** For the end-to-end test: act as if the phone turned to [rotation] (no sensor on the emulator). */
    @androidx.annotation.VisibleForTesting
    fun simulateRotation(rotation: Int) {
        currentRotation = rotation
        imageCapture?.targetRotation = rotation
        if (recording == null) videoCapture?.targetRotation = rotation
        rotateIcons(rotation)
    }

    // ---------------------------------------------------------------- updates

    /**
     * The strip under the top bar holds up to three things: the quick drop-down, the lens-style menu
     * and a picker (look or white balance). Stack whatever is showing, top to bottom, so nothing overlaps.
     */
    private fun stackTopStrip() {
        if (!::lensBar.isInitialized || !::wbPicker.isInitialized || !::lookPicker.isInitialized) return
        val panel = findViewById<View>(R.id.quickPanel) ?: return
        val y = if (panel.visibility == View.VISIBLE) panel.height.toFloat() else 0f
        if (lensBar.translationY != y) lensBar.translationY = y
        // lensBar has a 10 dp top margin; the pickers have 56 dp.
        val belowLens = if (lensBar.visibility == View.VISIBLE) y + dp(10) + lensBar.height + dp(8) else y + dp(10)
        val shift = belowLens - dp(56)
        if (lookPicker.translationY != shift) lookPicker.translationY = shift
        if (wbPicker.translationY != shift) wbPicker.translationY = shift
        // The grid stops short of whatever now sits on the viewfinder.
        if (grid.visibility == View.VISIBLE) grid.invalidate()
    }

    /** Darath's tone curve (quick settings, remembered); the moody default until changed. */
    private var toneCurve: ToneCurve.Curve = ToneCurve.Curve.DEFAULT
    private var toneLut: FloatArray = ToneCurve.Curve.DEFAULT.lut()

    private fun loadToneCurve() {
        toneCurve = ToneCurve.Curve.decode(prefs.getString("toneCurve", null)) ?: ToneCurve.Curve.DEFAULT
        toneLut = toneCurve.lut()
    }

    private fun setToneCurve(c: ToneCurve.Curve, save: Boolean) {
        toneCurve = c
        toneLut = c.lut()
        if (save) prefs.edit().putString("toneCurve", c.encode()).apply()
        // The viewfinder updates when the finger lifts (each update builds a new colour cube for the GPU).
        if (save) applyLookToPreview()
    }

    /** The curve for a Photo shot, or null when it is a straight line. */
    private fun photoToneLut(): FloatArray? = if (toneCurve.isIdentity) null else toneLut.copyOf()

    private var curvePanel: View? = null

    /**
     * Photoshop-style Curves over the viewfinder: drag the points, tap the line to add one, drag a
     * point out of the box to remove it. The viewfinder shows the curve live; it is saved and used
     * for every Photo shot until changed.
     */
    private fun showCurveEditor() {
        curvePanel?.let { return }
        // In the main layout, which keeps clear of the status and navigation bars (the buttons sat
        // under the gesture bar before), and above the mode strip so the shutter stays free.
        val root = findViewById<ConstraintLayout>(R.id.root)
        val editor = CurveView(this).apply {
            curve = toneCurve
            onChange = { c, done ->
                try { setToneCurve(c, save = done) } catch (t: Throwable) { Log.e(TAG, "Curve update failed", t) }
            }
        }
        fun button(t: String, click: () -> Unit) = TextView(this).apply {
            text = t; textSize = 14f; setTextColor(0xFFFFFFFF.toInt())
            setPadding(dp(16), dp(10), dp(16), dp(10))
            minHeight = dp(44); gravity = Gravity.CENTER
            background = ContextCompat.getDrawable(context, R.drawable.bg_button_light)
            setOnClickListener { click() }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { marginEnd = dp(8) }
        }
        val title = TextView(this).apply {
            text = "Curve"; textSize = 15f; setTextColor(0xFFFFFFFF.toInt())
            setPadding(0, 0, 0, dp(6))
        }
        val hint = TextView(this).apply {
            text = "Drag a dot to move it. Double-tap the line to add a dot; double-tap a dot to remove it. Used for every photo until you change it (not film recipes)."
            textSize = 11f; setTextColor(0xB3FFFFFF.toInt()); setPadding(0, dp(6), 0, dp(8))
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(button("Default") { editor.curve = ToneCurve.Curve.DEFAULT; setToneCurve(ToneCurve.Curve.DEFAULT, true) })
            addView(button("Straight") { editor.curve = ToneCurve.Curve.STRAIGHT; setToneCurve(ToneCurve.Curve.STRAIGHT, true) })
            addView(button("Done") { closeCurveEditor() }.apply {
                // The main action stands out (the dark chips were hard to see on the dark card).
                background = ContextCompat.getDrawable(context, R.drawable.bg_chip_selected)
                setTextColor(0xFF000000.toInt())
            })
        }
        // As big as the room between the top bar and the mode strip allows (Darath: easier to control by touch).
        val stripTop = findViewById<View>(R.id.modeStrip).top.takeIf { it > 0 } ?: (root.height * 3 / 4)
        val room = stripTop - findViewById<View>(R.id.topBar).bottom - dp(8) - dp(150) // title, hint, buttons
        val size = minOf(root.width - root.paddingLeft - root.paddingRight - dp(24), room).coerceAtLeast(dp(200))
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(12), dp(4), dp(12))
            setBackgroundColor(0xD9000000.toInt())
            isClickable = true
            addView(title)
            addView(editor, LinearLayout.LayoutParams(size, size))
            addView(hint, LinearLayout.LayoutParams(size, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(buttons)
            elevation = dp(12).toFloat()
        }
        root.addView(card, ConstraintLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            startToStart = ConstraintLayout.LayoutParams.PARENT_ID
            endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
            bottomToTop = R.id.modeStrip
            bottomMargin = dp(4)
        })
        curvePanel = card
        coverControls(true)
        reveal(card)
    }

    private fun closeCurveEditor() {
        curvePanel?.let { (it.parent as? ViewGroup)?.removeView(it); coverControls(false) }
        curvePanel = null
    }

    // ---------------------------------------------------------------- colour adjustments

    /** Darath's colour adjustments (quick settings "Colour", remembered); none until changed. */
    private var colourAdjust: ColourAdjust.Settings = ColourAdjust.Settings.NONE

    private fun loadColourAdjust() {
        colourAdjust = ColourAdjust.Settings.decode(prefs.getString("colourAdjust", null)) ?: ColourAdjust.Settings.NONE
        ColourAdjust.current = colourAdjust
        markColourButton()
    }

    /**
     * While a slider moves, only the next photo's settings change ([commit] false); when the finger
     * lifts they are saved and the viewfinder updates, as with the curve (each update is a new GPU cube).
     */
    private fun setColourAdjust(a: ColourAdjust.Settings, commit: Boolean) {
        colourAdjust = a
        ColourAdjust.current = a
        markColourButton()
        if (commit) {
            prefs.edit().putString("colourAdjust", a.encode()).apply()
            applyLookToPreview()
        }
    }

    /** The quick-settings button turns gold while any adjustment is on. */
    private fun markColourButton() {
        (findViewById<View>(R.id.btnColour) as? TextView)?.setTextColor(
            if (colourAdjust.isIdentity) getColor(R.color.fg) else getColor(R.color.accent),
        )
    }

    private var colourPanel: View? = null

    /**
     * Lightroom-style colour controls over the viewfinder, in two tabs so the card stays small:
     * "Basic" (Warmth, Tint, Vibrance, Saturation) and "Mix" (Hue, Saturation and Luminance of one
     * of eight colours). Tap a value to put that slider back to 0.
     */
    private fun showColourPanel() {
        colourPanel?.let { return }
        closeCurveEditor()
        val root = findViewById<ConstraintLayout>(R.id.root)
        val accent = getColor(R.color.accent)
        var band = 0
        var basicTab = true

        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        /** One slider row: name, bar (-100..100), value. [get] reads the current value, [set] makes the new settings. */
        fun slider(name: String, get: () -> Float, set: (Float) -> ColourAdjust.Settings): View {
            val label = TextView(this).apply {
                text = name; textSize = 13f; setTextColor(0xFFFFFFFF.toInt())
                layoutParams = LinearLayout.LayoutParams(dp(84), ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val value = TextView(this).apply {
                textSize = 13f; setTextColor(0xCCFFFFFF.toInt()); gravity = Gravity.END or Gravity.CENTER_VERTICAL
                minHeight = dp(44)
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            }
            val bar = android.widget.SeekBar(this).apply {
                max = 200
                progressTintList = android.content.res.ColorStateList.valueOf(0x00000000)
                progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x80FFFFFF.toInt())
                thumbTintList = android.content.res.ColorStateList.valueOf(accent)
                layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f)
            }
            fun show(v: Float) {
                val n = Math.round(v * 100)
                value.text = if (n == 0) "0" else "%+d".format(java.util.Locale.US, n)
                value.setTextColor(if (n == 0) 0xCCFFFFFF.toInt() else accent)
            }
            bar.progress = Math.round(get() * 100) + 100
            show(get())
            bar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: android.widget.SeekBar, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    // A small dead zone round the middle makes 0 easy to hit with a finger.
                    val v = (p - 100).let { if (kotlin.math.abs(it) <= 2) 0 else it } / 100f
                    show(v)
                    try { setColourAdjust(set(v), commit = false) } catch (t: Throwable) { Log.e(TAG, "Colour update failed", t) }
                }
                override fun onStartTrackingTouch(sb: android.widget.SeekBar) {}
                override fun onStopTrackingTouch(sb: android.widget.SeekBar) { setColourAdjust(colourAdjust, commit = true) }
            })
            value.setOnClickListener {
                bar.progress = 100; show(0f)
                setColourAdjust(set(0f), commit = true)
            }
            return LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), 0, dp(8), 0)
                addView(label); addView(bar); addView(value)
            }
        }

        fun FloatArray.with(i: Int, v: Float) = copyOf().also { it[i] = v }

        lateinit var fill: () -> Unit
        val swatches = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(4))
        }
        fun drawSwatches() {
            swatches.removeAllViews()
            for (i in 0 until 8) {
                swatches.addView(View(this).apply {
                    // A 32 dp dot inside a 44 dp touch target.
                    background = android.graphics.drawable.InsetDrawable(android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(ColourAdjust.BAND_SWATCHES[i])
                        if (i == band) setStroke(dp(3), 0xFFFFFFFF.toInt())
                    }, dp(6))
                    contentDescription = ColourAdjust.BAND_NAMES[i]
                    layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                    setOnClickListener { band = i; fill() }
                })
            }
        }
        fill = {
            rows.removeAllViews()
            if (basicTab) {
                rows.addView(slider("Warmth", { colourAdjust.warmth }) { colourAdjust.copy(warmth = it) })
                rows.addView(slider("Tint", { colourAdjust.tint }) { colourAdjust.copy(tint = it) })
                rows.addView(slider("Vibrance", { colourAdjust.vibrance }) { colourAdjust.copy(vibrance = it) })
                rows.addView(slider("Saturation", { colourAdjust.saturation }) { colourAdjust.copy(saturation = it) })
            } else {
                drawSwatches()
                rows.addView(swatches)
                val b = band
                val name = ColourAdjust.BAND_NAMES[b]
                rows.addView(slider("$name hue", { colourAdjust.hue[b] }) { colourAdjust.copy(hue = colourAdjust.hue.with(b, it)) })
                rows.addView(slider("Saturation", { colourAdjust.sat[b] }) { colourAdjust.copy(sat = colourAdjust.sat.with(b, it)) })
                rows.addView(slider("Luminance", { colourAdjust.lum[b] }) { colourAdjust.copy(lum = colourAdjust.lum.with(b, it)) })
            }
        }

        fun button(t: String, click: () -> Unit) = TextView(this).apply {
            text = t; textSize = 14f; setTextColor(0xFFFFFFFF.toInt())
            setPadding(dp(16), dp(10), dp(16), dp(10))
            minHeight = dp(44); gravity = Gravity.CENTER
            background = ContextCompat.getDrawable(context, R.drawable.bg_button_light)
            setOnClickListener { click() }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { marginEnd = dp(8) }
        }
        lateinit var basicBtn: TextView
        lateinit var mixBtn: TextView
        fun markTabs() {
            for ((btn, on) in listOf(basicBtn to basicTab, mixBtn to !basicTab)) {
                btn.background = ContextCompat.getDrawable(this, if (on) R.drawable.bg_chip_selected else R.drawable.bg_button_light)
                btn.setTextColor(if (on) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
            }
        }
        basicBtn = button("Basic") { basicTab = true; markTabs(); fill() }
        mixBtn = button("Mix") { basicTab = false; markTabs(); fill() }
        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, 0, dp(4))
            addView(TextView(this@MainActivity).apply {
                text = "Colour"; textSize = 15f; setTextColor(0xFFFFFFFF.toInt())
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(basicBtn); addView(mixBtn)
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(4), 0, 0)
            addView(button("Reset all") { setColourAdjust(ColourAdjust.Settings.NONE, commit = true); fill() })
            addView(button("Done") { closeColourPanel() }.apply {
                background = ContextCompat.getDrawable(context, R.drawable.bg_chip_selected)
                setTextColor(0xFF000000.toInt())
            })
        }
        markTabs(); fill()
        val width = root.width - root.paddingLeft - root.paddingRight - dp(16)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(10), dp(4), dp(10))
            setBackgroundColor(0xD9000000.toInt())
            isClickable = true
            addView(tabs, LinearLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(rows, LinearLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(buttons)
            elevation = dp(12).toFloat()
        }
        root.addView(card, ConstraintLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            startToStart = ConstraintLayout.LayoutParams.PARENT_ID
            endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
            bottomToTop = R.id.modeStrip
            bottomMargin = dp(4)
        })
        colourPanel = card
        coverControls(true)
        reveal(card)
    }

    private fun closeColourPanel() {
        colourPanel?.let { (it.parent as? ViewGroup)?.removeView(it); coverControls(false) }
        colourPanel = null
    }

    private fun setupQuickPanel() {
        findViewById<View>(android.R.id.content).viewTreeObserver.addOnGlobalLayoutListener { stackTopStrip() }
        findViewById<View>(R.id.btnCurve)?.setOnClickListener { closeColourPanel(); if (curvePanel == null) showCurveEditor() else closeCurveEditor() }
        findViewById<View>(R.id.btnColour)?.setOnClickListener { if (colourPanel == null) showColourPanel() else closeColourPanel() }
        val panel = findViewById<View>(R.id.quickPanel)
        val more = findViewById<View>(R.id.btnMore)
        more.setOnClickListener {
            val open = panel.visibility != View.VISIBLE
            closePickers()
            if (open) reveal(panel) else panel.visibility = View.GONE
            more.animate().rotation(if (open) 180f else 0f).setDuration(180).start()
            tap(it)
        }
    }

    /** If Tono closed unexpectedly last time, show what happened so Darath can send it to us. */
    private fun showLastCrash() {
        val text = CrashNote.takeLast(this) ?: return
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Tono closed unexpectedly last time")
            .setMessage("Copy this and send it over so it can be fixed:\n\n" + text.take(1500))
            .setPositiveButton("Copy") { _, _ ->
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("Tono crash", text))
                Toast.makeText(applicationContext, "Copied", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun setupUpdates() {
        findViewById<View>(R.id.btnSettings).setOnClickListener { showUpdateDialog() }
        updateBanner.setOnClickListener {
            val available = pendingUpdate ?: return@setOnClickListener
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(available.release.pageUrl)))
            } catch (_: Exception) {}
        }
    }

    override fun onResume() {
        super.onResume()
        // The camera reopens without the metering mode's region (and without an AE/AF lock, like the Pixel).
        previewView.post { applyBaseMetering() }
        ShotProcessing.onChange = { n -> showProcessingBadge(n) }
        showProcessingBadge(ShotProcessing.count)
        if (Updater.isDue(this)) checkForUpdate(showResult = false)
        startMotionWatch()
        sensorManager?.let { sm ->
            val g = sm.getDefaultSensor(android.hardware.Sensor.TYPE_GRAVITY)
                ?: sm.getDefaultSensor(android.hardware.Sensor.TYPE_ACCELEROMETER)
            g?.let { sm.registerListener(levelListener, it, android.hardware.SensorManager.SENSOR_DELAY_UI) }
            sm.getDefaultSensor(android.hardware.Sensor.TYPE_GYROSCOPE)?.let {
                sm.registerListener(gyroListener, it, android.hardware.SensorManager.SENSOR_DELAY_GAME)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        releaseLock(rebase = false)
        // A self-timer left running would fire with the camera closed.
        if (timerJob?.isActive == true) { timerJob?.cancel(); countdown.visibility = View.GONE }
        pendingShutter = false
        ShotProcessing.onChange = null
        motionJob?.cancel(); motionJob = null
        sensorManager?.unregisterListener(levelListener)
        sensorManager?.unregisterListener(gyroListener)
    }

    // ---------------------------------------------------------------- scene motion (wind)

    /** Share of the viewfinder that moves on its own (leaves in wind, people), after hand shake is taken out. */
    @Volatile private var sceneMotion = 0f
    /** Share of the viewfinder that is clipped white (a window, the sky): drives highlight recovery. */
    @Volatile private var brightShare = 0f

    /**
     * Stops darker to shoot RAW photo frames so a clipped window or sky keeps its detail (0 = none).
     * Grows with how much of the view is clipped, capped by [HighlightParams.maxStops]; the merge
     * and the developer bring the rest of the picture back to its usual brightness.
     */
    private fun highlightHoldStops(): Double {
        val hp = Tuning.highlights
        if (!hp.enabled || brightShare < hp.minShare) return 0.0
        val doublings = ln(brightShare.toDouble() / hp.minShare) / ln(2.0)
        return (hp.baseStops + hp.stopsPerDoubling * doublings).coerceIn(0.0, hp.maxStops)
    }
    private var motionStatus = "no short-exposure shot yet"
    private var motionJob: kotlinx.coroutines.Job? = null
    private var motionPrev: FloatArray? = null

    /** Watches small viewfinder snapshots a few times a second while Photo or Night is idle. */
    private fun startMotionWatch() {
        motionJob?.cancel()
        motionPrev = null
        motionJob = lifecycleScope.launch {
            while (true) {
                delay(350)
                if (busy || (mode != Mode.PHOTO && mode != Mode.NIGHT)) { motionPrev = null; continue }
                val bmp = try { previewView.bitmap } catch (_: Exception) { null } ?: continue
                if (mode == Mode.PHOTO && Tuning.faceTracking) {
                    val found = try { FaceTracker.detect(bmp) } catch (t: Throwable) { Log.w(TAG, "faces", t); emptyList() }
                    onFaces(found)
                } else if (faces.isNotEmpty()) { faces = emptyList(); faceBoxes.clear() }
                val small = withContext(Dispatchers.Default) {
                    val mw = 160; val mh = (160f * bmp.height / bmp.width).toInt().coerceIn(40, 400)
                    val sb = android.graphics.Bitmap.createScaledBitmap(bmp, mw, mh, true)
                    val px = IntArray(mw * mh); sb.getPixels(px, 0, mw, 0, 0, mw, mh)
                    if (sb !== bmp) sb.recycle()
                    FloatArray(mw * mh) { i -> val c = px[i]; 0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255) }
                }
                bmp.recycle()
                val clipLuma = Tuning.highlights.clipLuma
                brightShare = small.count { it >= clipLuma }.toFloat() / small.size
                val prev = motionPrev
                motionPrev = small
                if (prev == null || prev.size != small.size) continue
                val m = withContext(Dispatchers.Default) { motionShare(prev, small, 160, small.size / 160) }
                sceneMotion = if (sceneMotion == 0f) m else sceneMotion * 0.5f + m * 0.5f
            }
        }
    }

    /** Best global shift (hand shake) first, then the share of pixels that still differ well beyond the typical difference. */
    private fun motionShare(a: FloatArray, b: FloatArray, w: Int, h: Int): Float {
        val m = 4
        var best = Float.MAX_VALUE; var bx = 0; var by = 0
        for (dy in -3..3) for (dx in -3..3) {
            var s = 0f
            var y = m; while (y < h - m) { var x = m; while (x < w - m) { s += abs(a[y * w + x] - b[(y + dy) * w + x + dx]); x += 2 }; y += 2 }
            if (s < best) { best = s; bx = dx; by = dy }
        }
        val diffs = FloatArray((w - 2 * m) * (h - 2 * m))
        var k = 0
        for (y in m until h - m) for (x in m until w - m) diffs[k++] = abs(a[y * w + x] - b[(y + by) * w + x + bx])
        val sorted = diffs.copyOf(k).also { it.sort() }
        val typical = sorted[k / 2]
        val thr = maxOf(10f, 4f * typical)
        var moving = 0
        for (i in 0 until k) if (diffs[i] > thr) moving++
        return moving.toFloat() / k
    }

    private fun cam0() = camera

    /** For the end-to-end test (brightness dial check). */
    @androidx.annotation.VisibleForTesting
    fun cameraForTests(): Camera? = camera

    /**
     * The curve and colour cards cover the dial and the zoom pill: hide those while a card is open
     * so nothing peeks out from under it or catches a stray tap.
     */
    private fun coverControls(covered: Boolean) {
        dialRow.visibility = if (covered) View.INVISIBLE else View.VISIBLE
        zoomChips.visibility = when {
            covered -> View.INVISIBLE
            activeLens() == null && zoomChips.childCount > 1 -> View.VISIBLE
            else -> View.GONE
        }
    }

    /** Time for a manual exposure to reach the sensor: two frames of it, at least 150 ms. */
    private fun settleMs(): Long = maxOf(150L, (manualNight?.first ?: 0L) / 1_000_000 * 2 + 100)

    /** The sensor's lowest ISO, once known. */
    private var lowIsoBase: Int? = null

    /**
     * Photo: shoot at the sensor's lowest ISO and let the exposure run longer instead, as long as
     * the hand (gyro) and the scene allow; only what's left goes to gain. Darath wants clean,
     * grain-free pictures. [brightness] scales the exposure (Rich shoots a little darker).
     * Returns a description, or null when the camera's own choice is already as good.
     */
    @OptIn(ExperimentalCamera2Interop::class)
    private fun planLowIsoExposure(brightness: Double = 1.0): String? {
        val cam = camera ?: return null
        val st = lastSettled ?: return null
        val e = st.exposureNs ?: return null
        val iso = st.iso ?: return null
        val info = Camera2CameraInfo.from(cam.cameraInfo)
        val caps = info.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return null
        if (CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR !in caps) return null
        val isoR = info.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: return null
        val expR = info.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: return null
        lowIsoBase = isoR.lower
        val total = e.toDouble() * iso * brightness
        // Longest exposure that stays sharp: from the gyro, and short when the scene moves.
        val steadyMs = when {
            shake < 0.015f -> Tuning.night.lowIsoBracedMs
            shake < 0.05f -> Tuning.night.lowIsoSteadyMs
            shake < 0.12f -> Tuning.night.lowIsoHandMs
            else -> Tuning.night.lowIsoShakyMs
        }
        val moving = sceneMotion >= Tuning.night.motionThreshold
        // People in view: they move even when they try not to, so freeze them.
        val people = android.os.SystemClock.elapsedRealtime() - facesAt < 1500 && faces.isNotEmpty()
        val capMs = when {
            people -> minOf(steadyMs, Tuning.night.lowIsoPeopleMs)
            moving -> minOf(steadyMs, Tuning.night.lowIsoMotionMs)
            else -> steadyMs
        }
        val cap = minOf((capMs * 1_000_000).toLong(), expR.upper)
        val t = (total / isoR.lower).toLong().coerceIn(expR.lower, maxOf(expR.lower, cap))
        val newIso = (total / t).roundToInt().coerceIn(isoR.lower, isoR.upper)
        // Nothing to gain: the camera already chose (about) the lowest ISO.
        if (newIso >= iso * 9 / 10 && brightness == 1.0) return null
        manualNight = t to newIso
        useNeutralTonemap()
        return "low ISO: ${e / 1_000_000.0}ms ISO$iso -> ${t / 1_000_000.0}ms ISO$newIso (shake ${"%.3f".format(shake)}${if (people) ", people" else if (moving) ", moving" else ""})"
    }

    /** Caps each frame's exposure at [targetMs], raising ISO (at most 2x the preview's: Darath wants low ISO) to keep the brightness. */
    @OptIn(ExperimentalCamera2Interop::class)
    private fun planShortExposure(targetMs: Float, brightness: Double = 1.0): String? {
        val cam = camera ?: return null
        val st = lastSettled ?: return null
        val e = st.exposureNs ?: return null
        val iso = st.iso ?: return null
        val target = (targetMs * 1_000_000).toLong()
        if (brightness == 1.0 && e < target * 13 / 10) return null
        val info = Camera2CameraInfo.from(cam.cameraInfo)
        val caps = info.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return null
        if (CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR !in caps) return null
        val isoR = info.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: return null
        val total = e.toDouble() * iso * brightness
        // Don't push past 2x the preview's ISO or the sensor's limit; then expose as short as that allows.
        val maxIso = minOf(isoR.upper, iso * 2)
        var t = maxOf(minOf(target, e), (total / maxIso).toLong()).coerceAtMost(e)
        // Darker on purpose (highlight recovery): at the lowest ISO, a shorter exposure makes up the rest.
        if (total / t < isoR.lower) t = (total / isoR.lower).toLong()
        val expR = info.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        if (expR != null) t = t.coerceIn(expR.lower, expR.upper)
        if (brightness == 1.0 && t >= e * 9 / 10) return null
        val newIso = (total / t).roundToInt().coerceIn(isoR.lower, isoR.upper)
        manualNight = t to newIso
        useNeutralTonemap()
        return "${e / 1_000_000.0}ms ISO$iso -> ${t / 1_000_000.0}ms ISO$newIso"
    }

    // ---------------------------------------------------------------- leveller

    private var smoothPhi = Float.NaN

    private val levelListener = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(e: android.hardware.SensorEvent) {
            val x = e.values[0]; val y = e.values[1]; val z = e.values[2]
            val g = kotlin.math.sqrt(x * x + y * y + z * z)
            // Pointing at the sky or the floor: there is no horizon to level.
            if (g < 1f || abs(z) / g > 0.85f) { level.setTilt(null); nightGuide.setTilt(null, 0f); return }
            val phi = Math.toDegrees(kotlin.math.atan2(x.toDouble(), y.toDouble())).toFloat()
            smoothPhi = if (smoothPhi.isNaN() || abs(phi - smoothPhi) > 30f) phi else smoothPhi + 0.25f * (phi - smoothPhi)
            val base = (Math.round(smoothPhi / 90f) * 90).toFloat()
            val tilt = smoothPhi - base
            level.setTilt(if (abs(tilt) <= 12f) tilt else null, base)
            nightGuide.setTilt(if (abs(tilt) <= 12f) tilt else null, base)
        }
        override fun onAccuracyChanged(s: android.hardware.Sensor?, a: Int) {}
    }

    /** Hand shake in rad/s, smoothed; picks how long each Night frame can expose. */
    @Volatile private var shake = 0.05f
    private var shakeX = 0f
    private var shakeY = 0f

    private val gyroListener = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(e: android.hardware.SensorEvent) {
            val wx = e.values[0]; val wy = e.values[1]; val wz = e.values[2]
            val m = kotlin.math.sqrt(wx * wx + wy * wy + wz * wz)
            shake = 0.95f * shake + 0.05f * m
            shakeX = 0.85f * shakeX + 0.15f * (-wy * 8f)
            shakeY = 0.85f * shakeY + 0.15f * (-wx * 8f)
            nightGuide.setShake(shakeX, shakeY)
        }
        override fun onAccuracyChanged(s: android.hardware.Sensor?, a: Int) {}
    }

    // ---------------------------------------------------------------- white balance

    private val wbModes = listOf(
        CameraMetadata.CONTROL_AWB_MODE_AUTO to "AWB",
        CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT to "Sun",
        CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to "Cloud",
        CameraMetadata.CONTROL_AWB_MODE_SHADE to "Shade",
        CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT to "Tung",
        CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT to "Fluor",
    )

    private fun wbLabel(m: Int) = wbModes.firstOrNull { it.first == m }?.second ?: "AWB"

    private fun setupWhiteBalance() {
        wbMode = prefs.getInt("wb", CameraMetadata.CONTROL_AWB_MODE_AUTO)
        btnWb.text = wbLabel(wbMode)
        btnWb.setTextColor(getColor(if (wbMode == CameraMetadata.CONTROL_AWB_MODE_AUTO) R.color.fg else R.color.accent))
        btnWb.setOnClickListener {
            if (wbPicker.visibility == View.VISIBLE) { wbPicker.visibility = View.GONE; return@setOnClickListener }
            buildWbPicker()
            closePickers()
            reveal(wbPicker)
            tap(it)
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun buildWbPicker() {
        wbPicker.removeAllViews()
        val available = try {
            camera?.let {
                Camera2CameraInfo.from(it.cameraInfo)
                    .getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
            }?.toSet()
        } catch (_: Throwable) { null }
        for ((m, label) in wbModes) {
            if (available != null && m !in available) continue
            val selected = m == wbMode
            wbPicker.addView(pickerChip(label, selected) {
                run {
                    wbMode = m
                    prefs.edit().putInt("wb", m).apply()
                    btnWb.text = label
                    btnWb.setTextColor(if (m == CameraMetadata.CONTROL_AWB_MODE_AUTO) getColor(R.color.fg) else getColor(R.color.accent))
                    wbPicker.visibility = View.GONE
                    useNeutralTonemap()
                }
            })
        }
    }

    // ---------------------------------------------------------------- resolution

    /** 0 = standard (12 MP), 1 = middle (about 25 MP, 4 frames), 2 = maximum (50 MP). */
    /** New installs start at 12 MP: the quick RAW stack is the fast, people-friendly default (25/50 MP hold for longer). */
    private fun resLevel(): Int = prefs.getInt("resLevel", if (prefs.getBoolean("hiRes", false)) 2 else 0)
    private fun hiResWanted() = resLevel() > 0
    private fun midRes() = resLevel() == 1

    private fun nightHdr() = prefs.getBoolean("nightHdr", false)

    private fun richOn() = prefs.getBoolean("rich", false)
    /** Every standard Photo shot is a short RAW merge (at the standard size; 25/50 MP use SuperRes). */
    private fun photoStackActive() = mode == Mode.PHOTO && rawStackBound && resLevel() == 0 &&
        look !is FilmLook && flashMode != ImageCapture.FLASH_MODE_ON
    /** Merges run one at a time, also across a recreated screen. */
    private val stackLock get() = ShotProcessing.stackLock

    /**
     * Photos captured but not yet saved; the badge on the thumbnail spins while there are any.
     * The count lives in [ShotProcessing], which keeps saving them after Tono leaves the screen.
     */
    private val processingCount get() = ShotProcessing.count
    private fun processing(delta: Int) {
        runOnUiThread {
            if (delta > 0) ShotProcessing.begin(applicationContext) else ShotProcessing.end(applicationContext)
        }
    }
    private fun showProcessingBadge(n: Int) {
        findViewById<View>(R.id.processingBadge)?.visibility = if (n > 0) View.VISIBLE else View.GONE
    }
    /** Too many multi-frame shots waiting would run out of memory: ask for a moment instead. */
    private fun queueFull(): Boolean {
        if (processingCount < MAX_QUEUED) return false
        Toast.makeText(this, "Still processing, one moment…", Toast.LENGTH_SHORT).show()
        return true
    }
    /** Rich is a 12 MP stack: at 25/50 MP the multi-frame high-res takes over. */
    private fun richActive() = mode == Mode.PHOTO && richOn() && activeLens() == null && look !is FilmLook && resLevel() == 0

    private fun updateHdrButton() {
        btnRich.visibility = if (mode == Mode.PHOTO) View.VISIBLE else View.GONE
        btnRich.alpha = if (richOn()) 1f else 0.45f
        btnRich.setTextColor(getColor(if (richOn()) R.color.accent else R.color.fg))
        btnRich.paintFlags = if (richOn()) btnRich.paintFlags and android.graphics.Paint.STRIKE_THRU_TEXT_FLAG.inv()
            else btnRich.paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
        btnHdr.visibility = if (mode == Mode.NIGHT && !nightUsesExtension) View.VISIBLE else View.GONE
        btnHdr.alpha = if (nightHdr()) 1f else 0.45f
        btnHdr.setTextColor(getColor(if (nightHdr()) R.color.accent else R.color.fg))
        btnHdr.paintFlags = if (nightHdr()) btnHdr.paintFlags and android.graphics.Paint.STRIKE_THRU_TEXT_FLAG.inv()
            else btnHdr.paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
    }

    private fun setupResolution() {
        btnRich.setOnClickListener {
            val on = !richOn()
            // Rich is a 12 MP stack: turning it on goes back to 12 MP.
            prefs.edit().putBoolean("rich", on).apply { if (on) putInt("resLevel", 0) }.apply()
            bindCamera(keepLock = true)
            Toast.makeText(this, if (on) "Rich on: 4 frames merged for fuller colour and depth (12 MP)" else "Rich off", Toast.LENGTH_SHORT).show()
        }
        btnHdr.setOnClickListener {
            val on = !nightHdr()
            prefs.edit().putBoolean("nightHdr", on).apply()
            updateHdrButton()
            Toast.makeText(this, if (on) "Night HDR on: brighter shadows, held-back highlights" else "Night HDR off", Toast.LENGTH_SHORT).show()
        }
        btnRes.setOnClickListener {
            prefs.edit().putInt("resLevel", (resLevel() + 1) % 3).apply()
            pendingResToast = true
            bindCamera(keepLock = true)
        }
    }

    private var pendingResToast = false
    @Volatile private var lastSettled: MaxResCapture.Settled? = null
    private var maxRes: MaxResCapture.Support? = null
    private var maxResCheckedFor: String? = null
    private var maxResReport = "not checked"

    @OptIn(ExperimentalCamera2Interop::class)
    private fun mainCameraId(): String? = try {
        camera?.let { Camera2CameraInfo.from(it.cameraInfo).cameraId }
    } catch (_: Throwable) { null }

    /** Full-sensor shots: plain Photo mode, main back camera, no lens style or film RAW. */
    private fun maxResActive(): Boolean =
        mode == Mode.PHOTO && resLevel() == 2 && maxRes != null && activeLens() == null &&
            lens == Lens.MAIN && lensFacing == CameraSelector.LENS_FACING_BACK &&
            imageCapture?.outputFormat != ImageCapture.OUTPUT_FORMAT_RAW_JPEG

    /** No full-sensor route: build the extra resolution from several frames instead. */
    private fun superResActive(): Boolean =
        mode == Mode.PHOTO && (midRes() || (resLevel() == 2 && (maxRes == null || activeLens() != null))) &&
            maxResCheckedFor != null && lens == Lens.MAIN && lensFacing == CameraSelector.LENS_FACING_BACK &&
            look !is FilmLook

    private fun checkMaxRes() {
        if (lensFacing != CameraSelector.LENS_FACING_BACK || lens != Lens.MAIN) return
        val id = mainCameraId() ?: return
        if (id == maxResCheckedFor) return
        maxResCheckedFor = id
        maxRes = MaxResCapture.support(this, id)
        maxResReport = MaxResCapture.describe(this, id) + " -> " +
            (maxRes?.let { "${it.size.width}x${it.size.height} on camera ${it.cameraId}${it.physicalId?.let { p -> " via sensor $p" } ?: ""}" } ?: "not available")
        Log.i(TAG, "Full-sensor: $maxResReport")
    }

    private fun superScale() = if (midRes()) SuperRes.MID_SCALE else SuperRes.SCALE.toFloat()
    private fun superFrames() = if (midRes()) SuperRes.MID_FRAMES else SuperRes.FRAMES

    private fun updateResLabel() {
        updateHdrButton()
        checkMaxRes()
        val base = imageCapture?.resolutionInfo?.resolution
        val size = when {
            richActive() -> base
            maxResActive() -> maxRes!!.size
            superResActive() && base != null -> superScale().let { k -> Size((base.width * k).roundToInt(), (base.height * k).roundToInt()) }
            else -> base
        }
        btnRes.visibility = if (mode == Mode.PHOTO && size != null) View.VISIBLE else View.GONE
        if (size == null) return
        val mp = (size.width.toLong() * size.height / 1_000_000.0).roundToInt()
        btnRes.text = "${mp}MP"
        Log.i(TAG, "Photo size ${size.width}x${size.height} (hiRes wanted ${hiResWanted()})")
        if (pendingResToast) {
            pendingResToast = false
            val note = when {
                superResActive() && richOn() && activeLens() == null -> ", built from ${superFrames()} frames (Rich is for 12 MP)"
                superResActive() -> ", built from ${superFrames()} frames (hold still for a moment)"
                hiResWanted() && lens != Lens.MAIN -> ". 25 and 50 MP work on the main camera (1x and 2x)"
                hiResWanted() && look is FilmLook -> ". 25 and 50 MP aren't available with film recipes"
                else -> ""
            }
            Toast.makeText(this, "Photos at ${size.width}×${size.height}, $mp MP$note", Toast.LENGTH_SHORT).show()
        }
    }

    private fun checkForUpdate(showResult: Boolean) {
        lifecycleScope.launch {
            val state = Updater.check(applicationContext)
            pendingUpdate = state as? Updater.State.Available
            val available = pendingUpdate
            if (available != null) {
                updateBanner.text = getString(R.string.update_ready, available.release.number.toInt())
                updateBanner.visibility = View.VISIBLE
            } else {
                updateBanner.visibility = View.GONE
            }
            if (showResult) {
                val msg = when (state) {
                    is Updater.State.Available -> getString(R.string.update_ready, state.release.number.toInt())
                    is Updater.State.UpToDate -> getString(R.string.updates_up_to_date)
                    is Updater.State.Failed -> state.message
                }
                Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showUpdateDialog() {
        Updater.forgetOldKey(this)
        val details = "Viewfinder: $lookStatus\nColour adjust: ${colourAdjust.describe()}\nTone curve: $tonemapStatus\nFilm RAW: $rawStatus" +
                    "\nNight/Rich: ${if (rawStackBound) "Tono RAW merge" else if (nightUsesExtension) "phone night mode" else "Tono JPEG merge"}; last: $stackStatus" +
                    "\nFlash: $flashStatus" +
                    "\nMetering: ${metering.label}; AE/AF lock: ${meterLock?.describe(evShown) ?: "off"}" +
                    "\nStuck frames: $stuckStatus" +
                    "\nProcessing: ${GpuFilters.status}" +
                    "\nHigh-res (last): ${SuperRes.lastReport}" +
                    "\nSteady viewfinder: ${when {
                        stabilisedPreview -> "on"
                        mode == Mode.NIGHT -> "off in Night (tripod-style hold)"
                        stabiliseFailed && rawStackBound -> "off while RAW stacking (the phone can't do both)"
                        stabiliseFailed -> "not possible with this setup"
                        else -> "not offered by this lens"
                    }}" +
                    "\nWind/motion: now ${"%.3f".format(sceneMotion)}; last: $motionStatus" +
                    "\nNeural denoise: ${NeuralDenoise.status}" +
                    "\nAuto colour (last photo): ${PhotoDeveloper.lastAutoWeights}" +
                    "\nFull sensor: $maxResReport" +
                    "\nLens depth: ${DepthEstimator.status}" +
                    (if (DepthEstimator.accelReport.isNotEmpty()) "\nDepth speed check: ${DepthEstimator.accelReport}" else "") +
                    "\nLast photo time: ${CaptureTimings.lastSummary}\nLast lens photo: ${PhotoDeveloper.lastLensNote}"
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.updates_title)
            .setMessage(
                getString(R.string.updates_body, Updater.currentVersionName(this)) +
                    "\n\nWhat the camera did (send this along with any problem):\n" + details
            )
            .setPositiveButton(R.string.updates_check) { _, _ -> checkForUpdate(showResult = true) }
            .setNeutralButton("Copy info") { _, _ ->
                getSystemService(android.content.ClipboardManager::class.java)
                    ?.setPrimaryClip(android.content.ClipData.newPlainText("Tono info", "Tono ${Updater.currentVersionName(this)}\n$details"))
                Toast.makeText(applicationContext, "Copied", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.updates_close, null)
            .show()
    }

    // ---------------------------------------------------------------- keys

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
            keyCode == KeyEvent.KEYCODE_CAMERA
        ) {
            if (event?.repeatCount == 0) onShutter()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        super.onDestroy()
        recording?.stop()
        effect?.close()
        cameraExecutor.shutdown()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    companion object {
        /** Emulators have no flash unit: end-to-end tests set this to run the flash code path anyway. */
        @JvmStatic @Volatile var fakeFlashUnitForTests = false
        private val stabiliseFailedSetups: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())
        /** Shots allowed to wait for processing at once (each holds its frames in memory). */
        private const val MAX_QUEUED = 4
        /** How long a single frame may take to arrive (plus twice its exposure) before the shot gives up on it. */
        private const val FRAME_TIMEOUT_MS = 4000L
        private const val TAG = "Tono"
        private const val FILM_LOOK = "film"
        private const val DEFAULT_MAIN_FOCAL = 24.0
    }
}
