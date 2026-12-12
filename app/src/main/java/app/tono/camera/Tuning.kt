package app.tono.camera

/**
 * Tuning numbers for the multi-frame modes, kept in one mutable place so tests and the optimiser
 * can sweep them. Defaults are the shipped values. Each merge reads a snapshot when it starts.
 */
object Tuning {
    @Volatile var night = NightParams()
    @Volatile var superRes = SuperResParams()
    @Volatile var flashFusion = FlashFusionParams()
    /** RAW demosaic: our edge-directed colour-difference method (true) or Malvar-He-Cutler (false). */
    @Volatile var directionalDemosaic = true
    /** RAW develop: even out the two green pixel kinds before the demosaic (no 2-pixel grid on smooth areas). */
    @Volatile var greenMatch = true

    /**
     * Run the depth model on the Tensor TPU (NNAPI) or GPU when either matches the CPU's depth map
     * and is faster (checked once per app version). False keeps it on the CPU.
     */
    @Volatile var depthAccelerated = true

    /**
     * Sharper depth outlines: besides the whole frame, the depth model looks at four close-ups whose
     * detail is fused in ([DepthFusion]). Five model runs instead of one.
     */
    @Volatile var depthDetail = true

    /** Fix hot and stuck pixels in the raw before the demosaic. */
    @Volatile var hotPixels = true

    /**
     * Dark scenes stay dark: below a scene brightness of [darkEv] (EV at ISO 100, a lit room), each
     * stop darker is shown [darkSlope] of a stop darker than the usual mid-grey, at most [darkMaxStops].
     * The Pixel shows a room at EV -1 at about 1/40 of mid-grey; this gives about 1/20.
     */
    @Volatile var darkEv = 6.0
    /** Photo, Rich, 25/50 MP and lens styles: the RAW develop is never lighter than the viewfinder (the phone's own frame). */
    @Volatile var matchViewfinder = true
    /**
     * When the photographer meters (Spot, Centre-weighted, a tap or the AE/AF lock), the RAW
     * develop matches the viewfinder's brightness exactly instead of choosing its own. Night keeps
     * its own brightness but at most [nightMeteredLiftStops] above the metered viewfinder.
     */
    @Volatile var followMetering = true
    @Volatile var nightMeteredLiftStops = 0.5
    @Volatile var darkSlope = 0.6
    @Volatile var darkMaxStops = 4.5f

    /**
     * RAW black point: flare and haze (shooting toward the light) lift the darkest tones and wash a
     * picture out. The darkest [blackQuantile] of the scene is pulled [blackShare] of the way to black,
     * at most [blackMax] (display-linear), so real shadow detail stays.
     */
    @Volatile var blackQuantile = 0.004f
    @Volatile var blackShare = 0.8f
    @Volatile var blackMax = 0.02f
    /** Photo: follow faces in the viewfinder for focus and exposure, and keep them sharp in lens styles. */
    @Volatile var faceTracking = true
    /** Highlight recovery for backlit Photo shots (RAW 12 MP stack and 25/50 MP). */
    @Volatile var highlights = HighlightParams()
}

/**
 * Darath, 2026-12-12 (backlit room): the Pixel keeps the whole window view but looks flat; Tono
 * kept the mood but blew the window out. Wanted: in between. When the viewfinder shows a clipped
 * area, RAW photo frames are shot darker (the merge cleans the shadows that get lifted back), and
 * the developer rolls highlights off over the scene's real range. Shadows and contrast stay.
 */
data class HighlightParams(
    val enabled: Boolean = true,
    /** Viewfinder luma (0..255) counted as clipped. */
    val clipLuma: Float = 245f,
    /** Clipped share of the viewfinder where holding starts. */
    val minShare: Float = 0.002f,
    /** Stops darker at [minShare], plus [stopsPerDoubling] for every doubling of the share, up to [maxStops]. */
    val baseStops: Double = 0.5,
    val stopsPerDoubling: Double = 0.3,
    val maxStops: Double = 1.5,
    /** Extra frames for the 12 MP stack while holding, to clean the lifted shadows. */
    val extraFrames: Int = 2,
    /** Display-linear level where the highlight roll-off starts while holding (sRGB about 180); mid-tones below it are untouched. */
    val knee: Double = 0.45,
    /** The developer maps this quantile of the scene to white (above it clips). */
    val rangeQuantile: Double = 0.998,
    val minRange: Double = 1.2,
    val maxRange: Double = 6.0,
)

data class NightParams(
    // Capture
    val holdMs: Long = 3000L,
    val minFrames: Int = 6,
    val maxFrames: Int = 15,
    val richFrames: Int = 4,
    /** Frames in a standard Photo shot (RAW merge). */
    val photoFrames: Int = 3,
    // Alignment and ghost rejection
    val tile: Int = 32,
    /** A tile counts fully while its match cost is under this many times the median cost. */
    val ghostCostRatio: Float = 1.05f,
    /** Tiles whose weight falls below this are dropped. */
    val ghostMinWeight: Float = 0.079f,
    /** Noise calibration: median tile cost, capped at 1.5x this quantile (so a frame full of moving leaves can't pass as noise). */
    val ghostQuantile: Float = 0.25f,
    /** Per-pixel motion check (RAW merge): 3x3 mean |difference| / expected noise. Full weight up to lo, none from hi. */
    val pixelRobust: Boolean = true,
    val pixelLo: Float = 1.6f,
    val pixelHi: Float = 3.0f,
    /** Scene motion (wind, people) from the viewfinder above this keeps exposures short. */
    val motionThreshold: Float = 0.04f,
    /** Photo: longest exposure per frame when the scene moves (ms). */
    val motionPhotoMs: Float = 4f,
    /** Night: longest exposure per frame when the scene moves (ms). */
    val motionNightMs: Long = 50L,
    // Denoise
    val chromaRadius: Int = 5,
    val lumaRadius: Int = 3,
    /** Guided-filter eps = (k * sigma * (bias - mean/255))^2 for the fine pass. */
    val lumaEpsK: Float = 1.39f,
    val lumaEpsBias: Float = 1.6f,
    val lumaBlendBase: Float = 1.0f,
    val lumaBlendDark: Float = 0.498f,
    /** Wide pass for low-frequency blotches. */
    val wideEpsK: Float = 1.007f,
    val wideEpsBias: Float = 1.8f,
    val wideBlendBase: Float = 0.054f,
    val wideBlendDark: Float = 0.5f,
    // Tone (HDR and Rich)
    val hdrCompress: Float = 0.55f,
    val richCompress: Float = 0.78f,
    val gainMin: Float = 0.8f,
    val hdrGainMax: Float = 4f,
    val richGainMax: Float = 2f,
    val hdrBaseEps: Float = 0.04f,
    val richLocalContrast: Float = 0.3f,
    val richChroma: Float = 1.06f,
    /**
     * Low-ISO Photo exposure: longest frame time (ms) by hand steadiness from the gyro (braced,
     * steady, normal hand, shaky) and when the scene moves. ISO only rises past the sensor's
     * lowest when the frame can't get longer.
     */
    val lowIsoBracedMs: Long = 125L,
    val lowIsoSteadyMs: Long = 66L,
    val lowIsoHandMs: Long = 33L,
    val lowIsoShakyMs: Long = 16L,
    val lowIsoMotionMs: Long = 16L,
    /** Faces in view: frames at most this long (1/125 s) so people stay sharp. */
    val lowIsoPeopleMs: Long = 8L,
    /** Photo/Rich: request all frames at once so they're taken back to back (false = one by one). */
    val burst: Boolean = false, // all-at-once stalled after the first frame on Darath's phone (build 134-136)
    /** S-curve on plain (no lens style) RAW-stacked photos, 0 = off (ToneCurve). */
    val sCurve: Float = 0.35f, // unused since build 139: the Curve slider (ToneCurve, pref "curve") sets it
    /** Leica-style micro-contrast pop on every shot except film recipes (MicroPop; 0 = off, 1 = tuned look). */
    val pop: Float = 1.0f,
    /** Extra RAW frames for a zoomed lens style (only the middle of each frame is used). */
    val zoomExtraFrames: Int = 2,
    /**
     * Colour after a RAW develop. The DNG matrices give measured colour without the saturation a
     * camera's own rendering adds, so photos looked pale, skin grey and reds maroon (Darath,
     * 2026-12-08). Chroma is raised by this factor before the curve and look.
     */
    val rawChroma: Float = 1.22f,
    /**
     * Near-neutral colours (walls, greys, whites) don't get [rawChroma]: a slight white-balance cast
     * there was being amplified into a yellow-green tint (Darath, 2026-12-08, bathroom on Vivid).
     * Below a relative chroma of [neutralLo] (chroma / brightness) the colour is scaled by
     * [neutralKeep] instead, easing the cast; above [neutralHi] the full boost applies.
     */
    val neutralKeep: Float = 0.7f,
    val neutralLo: Float = 0.04f,
    val neutralHi: Float = 0.13f,
    /**
     * Hue-selective colour on RAW photos (ColourDepth). Darath, 2026-12-08: hues are right, but reds
     * lack depth and skin looks pale. Reds: darker by up to [redDepth], richer by [redChroma].
     * Skin: richer by [skinChroma], warmer by [skinWarmth] (0..255 colour-difference units).
     */
    val redDepth: Float = 0.07f,
    val redChroma: Float = 0.08f,
    val skinChroma: Float = 0.08f,
    val skinWarmth: Float = 2f,
    /** Noise assumed for the pop where no merge measured it (0..255 units): one frame, and 25/50 MP merges. */
    val popSigmaSingle: Float = 3f,
    /**
     * Flash frames are denoised first, but they are single frames, often at ISO 2000+ in a dark room
     * (Darath, 2026-12-08: grainy): the pop is cored harder so it doesn't bring the grain back.
     */
    val popSigmaFlash: Float = 5f,
    val popSigmaHiRes: Float = 2f,
    /**
     * Exposure-fusion local tone mapping strength (0 = off). HDR toggle uses its own stronger map.
     * Photo keeps it low so shadows stay deep (Darath chose the Leica-style pop as the default).
     */
    val fusionPhoto: Float = 0.25f,
    val fusionRich: Float = 0.7f,
    val fusionNight: Float = 0.6f,
    /** Tone fusion: guided-fit eps (smaller = gain hugs edges more), darkening share and floor. */
    val fusionEps: Float = 0.006f,
    val fusionDarken: Float = 0.3f,
    val fusionFloor: Float = 1.0f,
    /** Box radius (1/4-size pixels) of the edge-aware gain fit. */
    val fusionRadius: Int = 3,
    /** Edge-aware gain smoothing: reach in full-size pixels, and how much a brightness step (log) stops it. */
    val fusionSpatial: Float = 400f,
    val fusionRange: Float = 0.25f,
    /** Night only: run the neural denoiser when the merged picture's noise (sigma, 0..255) is at least this. */
    val neuralSigma: Float = 4f,
    /** The merge's sigma estimate reads texture as noise; the model is told sigma times this. */
    val neuralSigmaScale: Float = 0.6f,
    /** Strength of the usual filters after the neural pass (1 = unchanged). */
    val neuralFilterScale: Float = 1.0f,
    // Sharpen
    val sharpenThresholdSigma: Float = 2.5f,
    val sharpenAmount: Float = 0.32f,
)

data class SuperResParams(
    val frames: Int = 8,
    val scale: Int = 2,
    val midScale: Float = 1.4142f,
    val midFrames: Int = 6,
    /** Frames shifted more than this fraction of the width/height are left out. */
    val maxShiftFraction: Float = 0.03f,
    val sharpenAmount: Float = 0.6f,
    /** Frames less sharp than this share of the sharpest (handshake blur) are left out. */
    val minSharpness: Float = 0.75f,
    /** Local alignment grid (handheld frames turn a little, so one shift isn't right everywhere). */
    val tilesX: Int = 8,
    val tilesY: Int = 6,
    /** Per-pixel motion check vs the reference: full weight up to base + grad * local gradient, none at 2.5x that. */
    val robustness: Boolean = true,
    val robustBase: Float = 10f,
    val robustGrad: Float = 0.5f,
    /** RAW super-res: Gaussian splat width (output px) and sharpening (RAW has no phone sharpening). */
    val rawSplatSigma: Float = 0.6f,
    val rawSharpenAmount: Float = 1.0f,
    /**
     * RAW super-res motion check per pixel (people who move between frames come from the reference
     * only), with tolerance for edges of rawRobustGrad x the local gradient (leftover sub-pixel shift).
     */
    val rawRobust: Boolean = true,
    val rawRobustGrad: Float = 0.35f,
    /**
     * 25/50 MP from RAW frames. Darath wants every plain photo RAW-stacked (2026-12-07), so on;
     * JPEG super-res measured a little sharper in the synthetic tests and stays as the fallback.
     */
    val useRaw: Boolean = true,
)
