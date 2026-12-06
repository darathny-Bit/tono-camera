package qa

import android.os.Bundle
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File

/**
 * Collects result lines for one test area and writes them to
 * /sdcard/Android/data/app.tono.camera/files/qa/<area>.md (pulled by scripts/phone-full-test.sh),
 * the TonoQA log tag, and the test runner output.
 */
class QaReport(private val area: String) {
    private val lines = mutableListOf<String>()

    fun metric(name: String, value: Double, unit: String, limit: Double, higherIsBetter: Boolean = false): Boolean {
        val ok = if (higherIsBetter) value >= limit else value <= limit
        add("%s %s: %.2f %s (limit %s %.2f)".format(if (ok) "PASS" else "FAIL", name, value, unit, if (higherIsBetter) "≥" else "≤", limit))
        return ok
    }

    fun check(name: String, ok: Boolean, detail: String = ""): Boolean {
        add("${if (ok) "PASS" else "FAIL"} $name${if (detail.isNotEmpty()) ": $detail" else ""}")
        return ok
    }

    fun info(text: String) = add("INFO $text")

    private fun add(line: String) {
        lines += line
        Log.i("TonoQA", "[$area] $line")
        runCatching {
            InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("stream", "\n[$area] $line") })
        }
        flush()
    }

    private fun flush() = runCatching {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(ctx.getExternalFilesDir(null), "qa").apply { mkdirs() }
        File(dir, "$area.md").writeText("# $area\n\n" + lines.joinToString("\n") { "- $it" } + "\n")
    }

    val failures get() = lines.filter { it.startsWith("FAIL") }
}
