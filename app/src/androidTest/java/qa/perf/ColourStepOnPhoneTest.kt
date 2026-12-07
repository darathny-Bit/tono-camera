package qa.perf

import android.graphics.Bitmap
import android.graphics.BitmapFactory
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

    /**
     * Proves the look really changes the saved photo on the phone (not just in unit tests):
     * develop the same frame with Natural and each look, then compare the saved files.
     */
    @Test fun looksVisiblyChangeTheSavedPhoto() = runBlocking<Unit> {
        val jpeg = testJpeg(1600, 1200)
        suspend fun developed(look: Look): IntArray {
            val (uri, thumb) = PhotoDeveloper.developAndSave(context, jpeg, 0, false, look)
            thumb.recycle()
            val bmp = context.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it) }
            context.contentResolver.delete(uri, null, null)
            val px = IntArray(bmp.width * bmp.height); bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height); bmp.recycle()
            return px
        }
        fun luma(c: Int) = 0.2126 * ((c shr 16) and 0xFF) + 0.7152 * ((c shr 8) and 0xFF) + 0.0722 * (c and 0xFF)
        val natural = developed(Look.NATURAL)
        val problems = mutableListOf<String>()
        for (look in Look.ALL.filter { !it.identity }) {
            val out = developed(look)
            var diff = 0.0
            for (i in natural.indices step 7) {
                val a = natural[i]; val b = out[i]
                diff += (kotlin.math.abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)) +
                    kotlin.math.abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)) + kotlin.math.abs((a and 0xFF) - (b and 0xFF))) / 3.0
            }
            diff /= (natural.size + 6) / 7
            report("${look.label} change vs Natural on the phone", diff, "levels of 255", 6.0, lowerIsBetter = false)
            if (diff < 6.0) problems += "%s changes the saved photo by only %.1f/255 on average".format(look.label, diff)
            if (look.mono) continue
            val darkN = natural.map(::luma).sorted().take(natural.size / 10).average()
            val darkL = out.map(::luma).sorted().take(out.size / 10).average()
            report("${look.label} darkest 10% vs Natural", darkL - darkN, "levels", 0.0)
            if (darkL > darkN) problems += "%s lifts the shadows (%.1f levels brighter) instead of deepening them".format(look.label, darkL - darkN)
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }
}
