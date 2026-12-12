package com.power.screenrecorder

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Toast

/** Foreground service that owns the MediaProjection and the [Recorder] for one session. */
class RecorderService : Service() {

    private var projection: MediaProjection? = null
    private var recorder: Recorder? = null
    private var touchesBefore = -1 // -1 = we didn't touch the setting
    private val main = Handler(Looper.getMainLooper())

    private val projectionCallback = object : MediaProjection.Callback() {
        // Fired when the user stops from the status-bar chip / lock screen, or another app takes over.
        override fun onStop() { Log.i("RecorderService", "projection onStop"); stopRecording() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopRecording()
            return START_NOT_STICKY
        }
        if (recorder != null || intent == null) return START_NOT_STICKY

        var audio = intent.getIntExtra(EXTRA_AUDIO, Recorder.AUDIO_NONE)
        if (audio != Recorder.AUDIO_NONE &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) audio = Recorder.AUDIO_NONE

        // Android 14: startForeground (with the right type) MUST precede getMediaProjection.
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        // Playback capture is gated by the RECORD_AUDIO app-op too, which needs the mic FGS type in background.
        if (audio != Recorder.AUDIO_NONE && android.os.Build.VERSION.SDK_INT >= 30)
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        startForeground(NOTIF_ID, buildNotification(), type)
        isRunning = true

        val data: Intent? = if (android.os.Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_DATA)

        val mp = try {
            data?.let {
                getSystemService(MediaProjectionManager::class.java)
                    .getMediaProjection(intent.getIntExtra(EXTRA_RESULT, 0), it)
            }
        } catch (e: Exception) { Log.e("RecorderService", "getMediaProjection", e); null }
        if (mp == null) { fail(); return START_NOT_STICKY }
        projection = mp
        mp.registerCallback(projectionCallback, main) // must precede createVirtualDisplay (Android 14)

        if (intent.getBooleanExtra(EXTRA_TOUCHES, false)) setShowTouches(true)

        recorder = try {
            Recorder(this, mp, audio) { ok -> main.post { onFinished(ok) } }.also { it.start() }
        } catch (e: Exception) {
            Log.e("RecorderService", "recorder start", e)
            null
        }
        if (recorder == null) fail()
        return START_NOT_STICKY
    }

    private fun stopRecording() {
        val r = recorder
        if (r == null) { teardown(); return }
        r.stop() // async: onFinished() runs once the file is finalized
    }

    private fun onFinished(ok: Boolean) {
        Toast.makeText(this, if (ok) R.string.saved else R.string.save_failed, Toast.LENGTH_SHORT).show()
        teardown()
    }

    private fun fail() {
        Toast.makeText(this, R.string.save_failed, Toast.LENGTH_SHORT).show()
        teardown()
    }

    private fun teardown() {
        recorder = null
        setShowTouches(false)
        projection?.let {
            it.unregisterCallback(projectionCallback)
            it.stop()
        }
        projection = null
        isRunning = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        recorder?.stop()
        setShowTouches(false)
        isRunning = false
        super.onDestroy()
    }

    /** Toggles the system "show taps" dot. Needs WRITE_SECURE_SETTINGS (granted once via adb). */
    private fun setShowTouches(on: Boolean) {
        try {
            val cr = contentResolver
            if (on) {
                touchesBefore = Settings.System.getInt(cr, SHOW_TOUCHES, 0)
                if (touchesBefore == 0) Settings.System.putInt(cr, SHOW_TOUCHES, 1)
            } else if (touchesBefore != -1) {
                Settings.System.putInt(cr, SHOW_TOUCHES, touchesBefore)
                touchesBefore = -1
            }
        } catch (e: Exception) {
            touchesBefore = -1
        }
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW)
                    .apply { setShowBadge(false) }
            )
        }
        val stop = PendingIntent.getService(
            this, 0, Intent(this, RecorderService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_rec)
            .setContentTitle(getString(R.string.recording))
            .setContentText(getString(R.string.recording_text))
            .setWhen(System.currentTimeMillis())
            .setUsesChronometer(true)
            .setShowWhen(true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(stop)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop), stop).build())
            .apply {
                if (android.os.Build.VERSION.SDK_INT >= 31)
                    setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            }
            .build()
    }

    companion object {
        const val ACTION_STOP = "stop"
        const val EXTRA_RESULT = "r"
        const val EXTRA_DATA = "d"
        const val EXTRA_AUDIO = "a"
        const val EXTRA_TOUCHES = "t"
        private const val CHANNEL = "rec"
        private const val NOTIF_ID = 1
        private const val SHOW_TOUCHES = "show_touches"

        @Volatile
        var isRunning = false
            private set
    }
}
