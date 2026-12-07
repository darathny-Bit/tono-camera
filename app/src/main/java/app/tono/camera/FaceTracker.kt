package app.tono.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.util.Log
import android.view.View
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Finds faces in small viewfinder snapshots (ML Kit's on-device face detector, bundled in the
 * APK, no network). Faces come back in viewfinder (view) coordinates, so focus, exposure and the
 * lens-style blur can follow them.
 */
object FaceTracker {
    private const val TAG = "TonoFaces"
    /** Long side of the snapshot the detector sees: plenty for faces bigger than about 4% of the frame. */
    private const val WORK_LONG = 480

    private val detector by lazy {
        FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setMinFaceSize(0.06f)
                .build()
        )
    }

    @Volatile var status = "not used yet"; private set

    /** Faces in [view] (a viewfinder snapshot the size of the view), as view-pixel rectangles, biggest first. */
    suspend fun detect(view: Bitmap): List<RectF> {
        val k = WORK_LONG.toFloat() / maxOf(view.width, view.height)
        val small = if (k < 1f) Bitmap.createScaledBitmap(view, (view.width * k).toInt(), (view.height * k).toInt(), true) else view
        val scale = if (k < 1f) 1f / k else 1f
        return try {
            suspendCancellableCoroutine { cont ->
                detector.process(InputImage.fromBitmap(small, 0))
                    .addOnSuccessListener { faces ->
                        status = "working (${faces.size} face${if (faces.size == 1) "" else "s"} last look)"
                        cont.resume(faces.map { f ->
                            val b = f.boundingBox
                            RectF(b.left * scale, b.top * scale, b.right * scale, b.bottom * scale)
                        }.sortedByDescending { it.width() * it.height() })
                    }
                    .addOnFailureListener { e ->
                        status = "FAILED: ${e.javaClass.simpleName}: ${e.message}"
                        Log.w(TAG, "Face detection failed", e)
                        cont.resume(emptyList())
                    }
            }
        } finally {
            if (small !== view) small.recycle()
        }
    }

    /**
     * The face to follow: the biggest, unless a slightly smaller one is much nearer the middle.
     */
    fun pick(faces: List<RectF>, w: Int, h: Int): RectF? {
        if (faces.isEmpty()) return null
        val biggest = faces.first().width() * faces.first().height()
        return faces.filter { it.width() * it.height() >= 0.5f * biggest }.minByOrNull {
            val dx = it.centerX() / w - 0.5f; val dy = it.centerY() / h - 0.5f
            dx * dx + dy * dy
        }
    }
}

/** Thin gold corner brackets round the tracked face, like a camera's face-detect AF. */
class FaceBoxes @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 2f
        strokeCap = Paint.Cap.ROUND
    }
    private var main: RectF? = null
    private var others: List<RectF> = emptyList()

    fun show(mainFace: RectF?, rest: List<RectF>) {
        main = mainFace; others = rest
        invalidate()
    }

    fun clear() = show(null, emptyList())

    override fun onDraw(canvas: Canvas) {
        main?.let { draw(canvas, it, context.getColor(R.color.accent), 255) }
        for (r in others) draw(canvas, r, Color.WHITE, 140)
    }

    private fun draw(canvas: Canvas, r: RectF, color: Int, alpha: Int) {
        paint.color = color; paint.alpha = alpha
        // A little roomier than the face itself, square-ish like camera face frames.
        val s = maxOf(r.width(), r.height()) * 0.62f
        val l = r.centerX() - s; val t = r.centerY() - s; val rr = r.centerX() + s; val b = r.centerY() + s
        val c = s * 0.35f
        canvas.drawLine(l, t, l + c, t, paint); canvas.drawLine(l, t, l, t + c, paint)
        canvas.drawLine(rr, t, rr - c, t, paint); canvas.drawLine(rr, t, rr, t + c, paint)
        canvas.drawLine(l, b, l + c, b, paint); canvas.drawLine(l, b, l, b - c, paint)
        canvas.drawLine(rr, b, rr - c, b, paint); canvas.drawLine(rr, b, rr, b - c, paint)
    }
}
