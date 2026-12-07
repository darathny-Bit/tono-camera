package app.tono.camera

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Shots keep developing after Tono leaves the screen (Darath, 2026-12-07: opening the gallery
 * to check a photo stopped it). Two parts:
 *
 * - [scope] lives as long as the app process, not the screen, so closing the camera screen
 *   doesn't cancel a merge.
 * - While any shot is waiting, [ProcessingService] runs as a foreground service with a quiet
 *   "Saving photos" notification. Without it Android freezes a backgrounded app within seconds,
 *   and the merge only carried on once Tono was opened again.
 */
object ShotProcessing {
    private const val TAG = "TonoProcessing"

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** One merge at a time (each holds several full frames in memory). */
    val stackLock = kotlinx.coroutines.sync.Mutex()

    /** Shots captured but not yet saved (main thread only). */
    var count = 0
        private set

    /** The camera screen's badge, if one is showing. */
    var onChange: ((Int) -> Unit)? = null

    private var serviceOn = false

    /**
     * Called at the shutter press, while Tono is still on screen (Android only lets a visible app
     * start the service). If the shot fails before it reaches [begin], the service stops again
     * after a short while.
     */
    fun shutterPressed(context: Context) {
        startService(context)
        scope.launch {
            delay(30_000)
            if (count == 0) stopService(context)
        }
    }

    fun begin(context: Context) {
        count++
        if (count == 1) startService(context)
        onChange?.invoke(count)
    }

    private fun startService(context: Context) {
        if (serviceOn) return
        try {
            val app = context.applicationContext
            app.startForegroundService(Intent(app, ProcessingService::class.java))
            serviceOn = true
        } catch (t: Throwable) {
            // Not allowed right now (e.g. already in the background): the shot still develops,
            // it just may pause while Tono isn't on screen.
            Log.w(TAG, "Could not start the saving service", t)
        }
    }

    private fun stopService(context: Context) {
        if (!serviceOn) return
        serviceOn = false
        val app = context.applicationContext
        try { app.stopService(Intent(app, ProcessingService::class.java)) } catch (_: Throwable) {}
    }

    fun end(context: Context) {
        count = (count - 1).coerceAtLeast(0)
        if (count == 0) stopService(context)
        onChange?.invoke(count)
    }
}

class ProcessingService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.saving_channel), NotificationManager.IMPORTANCE_LOW)
                    .apply { setShowBadge(false) },
            )
        }
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_saving)
            .setContentTitle(getString(R.string.saving_photos))
            .setOngoing(true)
            .setProgress(0, 0, true)
            .build()
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, type) else startForeground(ID, n)
        } catch (t: Throwable) {
            Log.w("TonoProcessing", "startForeground refused", t)
            stopSelf()
        }
        // Nothing to redo if the system stops us: the shots live in memory, not in the intent.
        return START_NOT_STICKY
    }

    /** Android 15 limits media processing time; stop cleanly rather than be killed. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
    }

    companion object {
        private const val CHANNEL = "saving"
        private const val ID = 7
    }
}
