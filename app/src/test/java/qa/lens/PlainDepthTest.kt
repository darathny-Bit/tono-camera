package qa.lens

import app.tono.camera.LensStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The aperture ring with no lens style: the same calm blur as the lens styles (the widest stop
 * draws a real f/4) and nothing else, so the picture keeps the camera's own rendering.
 */
class PlainDepthTest {
    @Test fun widestStopDrawsF4AndSmallestStaysSmall() {
        val st = LensStyle.plain(24.0)
        assertTrue(st.isPlain)
        assertEquals(4.0, st.blurAperture(st.maxAperture), 1e-9)
        assertEquals(8.0, st.blurAperture(8.0), 1e-9)
        var prev = 0.0
        for (a in st.apertures) { val b = st.blurAperture(a); assertTrue("blur aperture rises with the stop", b > prev); prev = b }
    }

    @Test fun noVignetteGlowOrCast() {
        val st = LensStyle.plain(24.0)
        assertEquals(0.0, st.vignetteStops, 0.0)
        assertEquals(0.0, st.glow, 0.0)
        assertEquals(0.0, st.cornerSoftness, 0.0)
        assertEquals(0.0, st.warmth, 0.0)
    }

    @Test fun subtlerThanTheLensStylesAtTheCameraFraming() {
        // Wide open at 24 mm, a background 3 m behind a subject at 1.5 m blurs less than the 28 mm style.
        val plain = LensStyle.plain(24.0); val lumen = LensStyle.LUMEN_28
        val bp = plain.blurFraction(plain.blurAperture(plain.maxAperture), 1 / 1.5, 1 / 4.5)
        val bl = lumen.blurFraction(lumen.blurAperture(lumen.maxAperture), 1 / 1.5, 1 / 4.5)
        println("blur circle at f/1.4 setting: plain 24 mm ${"%.4f".format(bp)}, Lumen 28 ${"%.4f".format(bl)} of the long side")
        assertTrue(bp < bl)
        assertTrue("still visible (about 7 px on a 4000 px photo)", bp > 0.0015)
    }
}
