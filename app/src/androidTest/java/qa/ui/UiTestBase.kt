package qa.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import app.tono.camera.CaptureTimings
import app.tono.camera.MainActivity
import app.tono.camera.R
import org.junit.After
import org.junit.Rule
import qa.QaReport
import java.util.concurrent.CopyOnWriteArrayList

/** Shared set-up for the on-screen tests: launch the app, wait for the viewfinder, find and tap controls. */
abstract class UiTestBase {
    @get:Rule val permissions: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)

    protected val instr = InstrumentationRegistry.getInstrumentation()
    protected val ctx: Context get() = instr.targetContext
    protected val prefs get() = ctx.getSharedPreferences("tono", Context.MODE_PRIVATE)
    protected lateinit var scenario: ActivityScenario<MainActivity>
    protected val frames = CopyOnWriteArrayList<Long>()
    protected val savedUris = CopyOnWriteArrayList<android.net.Uri>()
    protected val shutters = CopyOnWriteArrayList<Long>()

    private val listener = object : CaptureTimings.Listener {
        override fun onPreviewFrame(timestampNs: Long) { frames += android.os.SystemClock.elapsedRealtimeNanos() }
        override fun onShutter(id: Long, atMs: Long) { shutters += atMs }
        override fun onSaved(id: Long, atMs: Long, uri: android.net.Uri) { savedUris += uri }
    }

    /** Fresh settings unless a test asks to keep them (persistence tests). */
    protected fun launch(clearPrefs: Boolean = true) {
        if (clearPrefs) prefs.edit().clear().commit()
        CaptureTimings.listener = listener
        scenario = ActivityScenario.launch(MainActivity::class.java)
        waitFor(8000) { frames.size >= 3 }
        idle(800)
    }

    @After fun tearDown() {
        if (::scenario.isInitialized) runCatching { scenario.close() }
        CaptureTimings.listener = null
        savedUris.forEach { runCatching { ctx.contentResolver.delete(it, null, null) } }
    }

    /** CI emulators are several times slower than a phone at camera work. */
    protected val onEmulator = android.os.Build.HARDWARE.let { it.contains("ranchu") || it.contains("goldfish") }
    protected fun slow(ms: Long) = if (onEmulator) ms * 3 else ms

    protected fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(25) }
        return cond()
    }

    protected fun idle(ms: Long = 400) { instr.waitForIdleSync(); Thread.sleep(ms); instr.waitForIdleSync() }

    protected fun <T> onUi(block: (MainActivity) -> T): T {
        var out: Any? = null
        scenario.onActivity { out = block(it) }
        @Suppress("UNCHECKED_CAST") return out as T
    }

    protected fun click(id: Int) { onUi { it.findViewById<View>(id).performClick() }; idle() }

    /** Timer, grid, WB, MP, HDR and RICH live in the quick panel under the top bar; the chevron opens it. */
    protected fun openQuickPanel() {
        if (onUi { it.findViewById<View>(R.id.quickPanel).visibility } != View.VISIBLE) click(R.id.btnMore)
        waitFor(slow(1000)) { onUi { it.findViewById<View>(R.id.quickPanel).isShown } }
    }

    protected fun closeQuickPanel() {
        if (onUi { it.findViewById<View>(R.id.quickPanel).visibility } == View.VISIBLE) click(R.id.btnMore)
    }

    /** Taps a quick-panel button the way a person would: open the panel first, and only tap it if it is shown. */
    protected fun clickQuick(id: Int) {
        openQuickPanel()
        check(onUi { it.findViewById<View>(id).isShown }) { "quick panel button ${'$'}{onUi { name(it.findViewById(id)) }} is not shown after opening the panel" }
        click(id)
    }

    /** Modes are the carousel's text labels. */
    protected fun selectMode(label: String) {
        onUi { a ->
            val c = a.findViewById<ViewGroup>(R.id.modeCarousel)
            (0 until c.childCount).map { c.getChildAt(it) as TextView }
                .first { it.text.toString().equals(label, ignoreCase = true) }.performClick()
        }
        idle(1500)
    }

    protected fun modeLabels(): List<String> = onUi { a ->
        val c = a.findViewById<ViewGroup>(R.id.modeCarousel)
        (0 until c.childCount).map { (c.getChildAt(it) as TextView).text.toString() }
    }

    /** Every visible, clickable control in the window, with its on-screen rectangle. */
    protected fun visibleControls(a: Activity): List<Pair<View, Rect>> {
        val out = mutableListOf<Pair<View, Rect>>()
        fun walk(v: View) {
            if (v.visibility != View.VISIBLE || v.alpha < 0.05f) return
            if (v.isClickable && v.width > 0 && v.height > 0) {
                out += v to screenRect(v)
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(a.window.decorView)
        return out
    }

    /**
     * Where a view sits on screen, ignoring its own rotation. getLocationOnScreen() maps the view's
     * top-left corner through its rotation, so a button turned 180° (the quick-panel chevron when open,
     * or any control the leveller turns) would look shifted by its own size.
     */
    protected fun screenRect(v: View): Rect {
        val p = v.parent as? View
        val loc = IntArray(2)
        if (p != null) { p.getLocationOnScreen(loc); loc[0] += v.left + v.translationX.toInt() - p.scrollX; loc[1] += v.top + v.translationY.toInt() - p.scrollY }
        else v.getLocationOnScreen(loc)
        return Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
    }

    protected fun name(v: View): String = runCatching { v.resources.getResourceEntryName(v.id) }.getOrNull()
        ?: (v as? TextView)?.text?.toString()?.takeIf { it.isNotBlank() }
        ?: v.contentDescription?.toString() ?: v.javaClass.simpleName

    protected fun report(area: String) = QaReport(area)
}
