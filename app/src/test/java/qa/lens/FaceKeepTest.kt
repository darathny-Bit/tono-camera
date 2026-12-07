package qa.lens

import app.tono.camera.LensRenderer
import app.tono.camera.LensShot
import app.tono.camera.LensStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Faces found by face tracking are never blurred, and the sharp area fades out with no hard edge. */
class FaceKeepTest {
    @Test fun facesStaySharpWithSoftEdge() {
        val w = 400; val h = 300
        val radius = FloatArray(w * h) { 10f }
        val face = floatArrayOf(0.4f, 0.3f, 0.6f, 0.6f)
        LensRenderer.keepFacesSharp(radius, w, h, listOf(face))
        val cx = w / 2; val cy = (0.45f * h).toInt()
        assertEquals("face centre must be sharp", 0f, radius[cy * w + cx], 1e-4f)
        assertEquals("far background untouched", 10f, radius[10 * w + 10], 1e-4f)
        // Walking right from the face, blur must come back gradually (no step bigger than 2 px).
        var prev = radius[cy * w + cx]
        for (x in cx until w) {
            val r = radius[cy * w + x]
            assertTrue("step at $x: $prev -> $r", r - prev <= 2f)
            assertTrue("blur must never shrink moving away", r >= prev - 1e-4f)
            prev = r
        }
    }

    @Test fun facesTurnWithThePhoto() {
        val shot = LensShot(LensStyle.LUMEN_28, 2.0, 0.5f, 0.5f, null, listOf(floatArrayOf(0.1f, 0.2f, 0.3f, 0.5f)))
        val t = LensRenderer.toStored(shot, 90).faces.single()
        // 90: (x, y) -> (y, 1 - x)
        assertEquals(0.2f, t[0], 1e-6f); assertEquals(0.7f, t[1], 1e-6f)
        assertEquals(0.5f, t[2], 1e-6f); assertEquals(0.9f, t[3], 1e-6f)
    }
}
