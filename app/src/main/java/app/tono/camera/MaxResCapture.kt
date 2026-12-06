package app.tono.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Full-sensor ("50 MP") stills. Phones with a quad-pixel sensor bin to ~12.5 MP in normal use and
 * only give the full resolution in Camera2's maximum-resolution sensor pixel mode, which CameraX
 * doesn't drive. So for one shot we open the camera ourselves in that mode, reuse the exposure,
 * focus and white balance the viewfinder had settled on, take one JPEG, and hand the camera back.
 */
object MaxResCapture {
    private const val TAG = "TonoMaxRes"

    /** What the viewfinder had settled on, from its latest frame. */
    data class Settled(
        val exposureNs: Long?,
        val iso: Int?,
        val focusDioptres: Float?,
        val gains: RggbChannelVector?,
        val transform: ColorSpaceTransform?,
        val frameDurationNs: Long?,
    )

    /** [physicalId] set: open the logical [cameraId] and stream from that physical sensor. */
    data class Support(val cameraId: String, val size: Size, val sensorOrientation: Int, val physicalId: String? = null)

    /** The camera and size to use for full-sensor shots, or null if the phone doesn't offer it. */
    fun support(context: Context, preferredId: String?): Support? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        val manager = context.getSystemService(CameraManager::class.java) ?: return null
        val ids = buildList {
            preferredId?.let { add(it) }
            try {
                preferredId?.let { id ->
                    addAll(manager.getCameraCharacteristics(id).physicalCameraIds)
                }
            } catch (_: Exception) {}
        }.distinct()
        for (id in ids) {
            try {
                val c = manager.getCameraCharacteristics(id)
                val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: continue
                if (CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR !in caps) continue
                if (c.get(CameraCharacteristics.LENS_FACING) != CameraMetadata.LENS_FACING_BACK) continue
                val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION) ?: continue
                val size = map.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width.toLong() * it.height } ?: continue
                if (size.width.toLong() * size.height < 20_000_000L) continue
                val orientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                if (id in manager.cameraIdList) return Support(id, size, orientation)
                // A physical sensor behind the main (logical) camera: reach it through the logical one.
                if (preferredId != null && id != preferredId) return Support(preferredId, size, orientation, id)
            } catch (t: Throwable) {
                Log.w(TAG, "Checking camera $id", t)
            }
        }
        return null
    }

    /** One-line report for the info screen: what each back camera offers. */
    fun describe(context: Context, preferredId: String?): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return "needs Android 12"
        val manager = context.getSystemService(CameraManager::class.java) ?: return "no camera service"
        return try {
            val id = preferredId ?: return "no camera"
            val c = manager.getCameraCharacteristics(id)
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet() ?: emptySet()
            val uhr = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR in caps
            val phys = c.physicalCameraIds.joinToString { p ->
                val pc = manager.getCameraCharacteristics(p)
                val pu = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR in
                    (pc.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet() ?: emptySet())
                val m = pc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
                    ?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width.toLong() * it.height }
                "$p(uhr=$pu max=$m open=${p in manager.cameraIdList})"
            }
            "camera $id uhr=$uhr; physical: ${phys.ifEmpty { "none" }}"
        } catch (t: Throwable) {
            "error ${t.message}"
        }
    }

    fun settledFrom(r: CaptureResult) = Settled(
        exposureNs = r.get(CaptureResult.SENSOR_EXPOSURE_TIME),
        iso = r.get(CaptureResult.SENSOR_SENSITIVITY),
        focusDioptres = r.get(CaptureResult.LENS_FOCUS_DISTANCE),
        gains = r.get(CaptureResult.COLOR_CORRECTION_GAINS),
        transform = r.get(CaptureResult.COLOR_CORRECTION_TRANSFORM),
        frameDurationNs = r.get(CaptureResult.SENSOR_FRAME_DURATION),
    )

    /**
     * Opens [support]'s camera in maximum-resolution mode and returns one JPEG. The caller must
     * have released the camera (unbound CameraX) first. Rotation is NOT applied: the frame is
     * in sensor orientation, turned by [Support.sensorOrientation] for an upright phone.
     */
    @SuppressLint("MissingPermission")
    suspend fun capture(context: Context, support: Support, settled: Settled?, neutralTonemap: Boolean): ByteArray {
        val manager = context.getSystemService(CameraManager::class.java)!!
        val thread = HandlerThread("TonoMaxRes").apply { start() }
        val handler = Handler(thread.looper)
        val executor = Executor { handler.post(it) }
        val reader = ImageReader.newInstance(support.size.width, support.size.height, ImageFormat.JPEG, 1)
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        try {
            return withTimeout(8000) {
                val dev = suspendCancellableCoroutine<CameraDevice> { cont ->
                    manager.openCamera(support.cameraId, executor, object : CameraDevice.StateCallback() {
                        override fun onOpened(d: CameraDevice) { cont.resume(d) }
                        override fun onDisconnected(d: CameraDevice) {
                            d.close()
                            if (cont.isActive) cont.resumeWithException(IllegalStateException("Camera disconnected"))
                        }
                        override fun onError(d: CameraDevice, error: Int) {
                            d.close()
                            if (cont.isActive) cont.resumeWithException(IllegalStateException("Camera error $error"))
                        }
                    })
                }
                device = dev
                val out = OutputConfiguration(reader.surface).apply {
                    support.physicalId?.let { setPhysicalCameraId(it) }
                    addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
                }
                val sess = suspendCancellableCoroutine<CameraCaptureSession> { cont ->
                    dev.createCaptureSession(SessionConfiguration(
                        SessionConfiguration.SESSION_REGULAR, listOf(out), executor,
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) { cont.resume(s) }
                            override fun onConfigureFailed(s: CameraCaptureSession) {
                                cont.resumeWithException(IllegalStateException("Full-resolution session refused"))
                            }
                        },
                    ))
                }
                session = sess
                val phys = support.physicalId
                val builder = if (phys != null)
                    dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE, setOf(phys))
                else dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                val req = builder.apply {
                    addTarget(reader.surface)
                    set(CaptureRequest.SENSOR_PIXEL_MODE, CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
                    if (phys != null) {
                        setPhysicalCameraKey(CaptureRequest.SENSOR_PIXEL_MODE, CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION, phys)
                    }
                    set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                    set(CaptureRequest.JPEG_ORIENTATION, 0)
                    if (settled?.exposureNs != null && settled.iso != null) {
                        set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                        set(CaptureRequest.SENSOR_EXPOSURE_TIME, settled.exposureNs)
                        set(CaptureRequest.SENSOR_SENSITIVITY, settled.iso)
                        settled.frameDurationNs?.let { set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(it, settled.exposureNs)) }
                    }
                    if (settled?.focusDioptres != null) {
                        set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                        set(CaptureRequest.LENS_FOCUS_DISTANCE, settled.focusDioptres)
                    }
                    if (settled?.gains != null && settled.transform != null) {
                        set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
                        set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                        set(CaptureRequest.COLOR_CORRECTION_GAINS, settled.gains)
                        set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, settled.transform)
                    }
                    if (neutralTonemap) {
                        set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_PRESET_CURVE)
                        set(CaptureRequest.TONEMAP_PRESET_CURVE, CameraMetadata.TONEMAP_PRESET_CURVE_SRGB)
                    }
                }.build()
                suspendCancellableCoroutine<ByteArray> { cont ->
                    reader.setOnImageAvailableListener({ r ->
                        val image = r.acquireNextImage() ?: return@setOnImageAvailableListener
                        try {
                            val buf = image.planes[0].buffer
                            val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
                            if (cont.isActive) cont.resume(bytes)
                        } finally {
                            image.close()
                        }
                    }, handler)
                    sess.capture(req, object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureFailed(
                            s: CameraCaptureSession, request: CaptureRequest,
                            failure: android.hardware.camera2.CaptureFailure,
                        ) {
                            if (cont.isActive) cont.resumeWithException(IllegalStateException("Capture failed (${failure.reason})"))
                        }
                    }, handler)
                }
            }
        } finally {
            try { session?.close() } catch (_: Throwable) {}
            try { device?.close() } catch (_: Throwable) {}
            reader.close()
            thread.quitSafely()
        }
    }
}
