package app.tono.camera

import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * How the exposure is measured, like a camera's metering switch (Darath, 2026-12-12: Tono only
 * ever metered the whole frame).
 *  - [MATRIX]: the phone's own whole-frame metering; a tap meters at the tapped spot, as before.
 *  - [CENTRE]: centre-weighted, a large box in the middle of the frame.
 *  - [SPOT]: a small spot in the middle, or at the tapped point while focus is held there.
 */
enum class Metering(val id: String, val label: String) {
    MATRIX("matrix", "Matrix metering"),
    CENTRE("centre", "Centre-weighted metering"),
    SPOT("spot", "Spot metering");

    fun next(): Metering = entries[(ordinal + 1) % entries.size]

    companion object {
        fun of(id: String?): Metering = entries.firstOrNull { it.id == id } ?: MATRIX

        /** The spot's side as a share of the viewfinder's width and height (under 1% of the area). */
        const val SPOT_SIZE = 0.08f

        /** Centre-weighted: the middle box's side as a share of the viewfinder (about 30% of the area). */
        const val CENTRE_SIZE = 0.55f

        /** A tap in Matrix meters a box this size at the tapped point (CameraX's default). */
        const val TAP_SIZE = 0.15f
    }
}

/**
 * The AE/AF lock from a long press on the viewfinder: the exposure (time and ISO at 0 on the
 * brightness dial) and the focus distance the camera settled on, held while the picture is
 * reframed. [manualExposure] and [manualFocus] say whether the camera takes them as manual
 * settings (Pixels do); otherwise the camera's own AE lock and the CameraX focus hold are used.
 * [u], [v]: the locked point, 0..1 across and down the viewfinder.
 */
data class ExposureLock(
    val exposureNs: Long,
    val iso: Int,
    val focusDioptres: Float?,
    val manualExposure: Boolean,
    val manualFocus: Boolean,
    val isoMin: Int,
    val isoMax: Int,
    val timeMinNs: Long,
    val timeMaxNs: Long,
    /** The viewfinder said the scene needs flash when the lock was taken (Auto flash still works). */
    val flashRequired: Boolean,
    val u: Float,
    val v: Float,
) {
    /**
     * Exposure time and ISO with the brightness dial at [ev] stops over the lock. ISO moves first
     * so the shutter time (and so motion blur) stays as locked; the shutter moves only when ISO
     * runs out of range, and never past [maxTimeNs] so the viewfinder stays fluid.
     */
    fun at(ev: Double, maxTimeNs: Long = MAX_PREVIEW_TIME_NS): Pair<Long, Int> {
        val total = exposureNs.toDouble() * iso * 2.0.pow(ev)
        var t = exposureNs.toDouble()
        var s = total / t
        if (s > isoMax) {
            s = isoMax.toDouble()
            t = minOf(total / s, maxOf(exposureNs, minOf(maxTimeNs, timeMaxNs)).toDouble())
        } else if (s < isoMin) {
            s = isoMin.toDouble()
            t = total / s
        }
        return t.toLong().coerceIn(timeMinNs, timeMaxNs) to s.roundToInt().coerceIn(isoMin, isoMax)
    }

    /** The frame duration for an exposure of [timeNs]: at least 1/30 s so the viewfinder keeps its rate. */
    fun frameDurationFor(timeNs: Long): Long = maxOf(timeNs, FRAME_30FPS_NS)

    fun describe(ev: Double): String {
        val (t, s) = at(ev)
        val shutter = if (t >= 1_000_000_000L) "%.1f s".format(t / 1e9) else "1/${(1e9 / t).roundToInt()} s"
        val focus = when {
            focusDioptres == null -> "focus held by the camera"
            focusDioptres <= 0f -> "focus at infinity"
            else -> "focus %.2f m".format(1f / focusDioptres)
        }
        return "$shutter ISO $s, $focus (${if (manualExposure) "manual" else "AE lock"}${if (manualFocus) ", manual focus" else ""})"
    }

    companion object {
        const val MAX_PREVIEW_TIME_NS = 66_666_666L
        const val FRAME_30FPS_NS = 33_333_333L
    }
}
