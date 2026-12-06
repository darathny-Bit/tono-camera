package qa.perf

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.tono.camera.Look
import app.tono.camera.PhotoDeveloper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

/**
 * Time the look adds to saving a full-size photo on the phone: develop the same 12 MP JPEG with
 * Natural (no colour step) and with each look; the difference is the colour step.
 */
@RunWith(AndroidJUnit4::class)
class ColourStepOnPhoneTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun testJpeg(w: Int = 4080, h: Int = 3072): ByteArray {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint()
        p.shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(),
            intArrayOf(0xFF3A6EA5.toInt(), 0xFFC89678.toInt(), 0xFF57703F.toInt(), 0xFFF0F0F0.toInt()), null, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        return ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it); bmp.recycle() }.toByteArray()
    }

    private fun developMs(jpeg: ByteArray, look: Look, runs: Int = 4): Double = runBlocking {
        val times = (0 until runs).map {
            val t0 = System.nanoTime()
            val (uri, thumb) = PhotoDeveloper.developAndSave(context, jpeg, 0, false, look)
            val ms = (System.nanoTime() - t0) / 1e6
            thumb.recycle(); context.contentResolver.delete(uri, null, null)
            ms
        }
        times.drop(1).sorted()[times.size / 2 - 1] // drop the first (cold) run, take the median
    }

    @Test fun colourStepOn12MpPhoto() {
        val jpeg = testJpeg()
        val base = developMs(jpeg, Look.NATURAL)
        report("Develop and save 12 MP, no look", base, "ms", Budgets.SHUTTER_TO_SAVED_P90)
        val slow = mutableListOf<String>()
        for (look in Look.ALL.filter { !it.identity }) {
            val step = developMs(jpeg, look) - base
            report("${look.label} colour step, 12 MP", step, "ms", Budgets.COLOUR_STEP_12MP)
            if (step > Budgets.COLOUR_STEP_12MP) slow += "%s adds %.0f ms".format(look.label, step)
        }
        assertTrue("Colour step too slow: " + slow.joinToString(), slow.isEmpty())
    }
}
