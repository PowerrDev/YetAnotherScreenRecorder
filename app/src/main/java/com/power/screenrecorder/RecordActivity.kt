package com.power.screenrecorder

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.RadioGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat

/**
 * Translucent, layout-less activity whose only job is to show the One UI (SESL) dialog,
 * collect permissions + screen-capture consent, hand off to [RecorderService] and finish.
 */
class RecordActivity : AppCompatActivity() {

    private var audio = Recorder.AUDIO_MEDIA_MIC
    private var touches = false
    private var dialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Launching the app while recording acts as "stop" (fallback if notifications are blocked).
        if (RecorderService.isRunning) {
            startService(Intent(this, RecorderService::class.java).setAction(RecorderService.ACTION_STOP))
            finish()
            return
        }
        if (savedInstanceState == null) showDialog()
    }

    private fun showDialog() {
        val prefs = getSharedPreferences("p", Context.MODE_PRIVATE)
        val view = layoutInflater.inflate(R.layout.dialog_record, null)
        val group = view.findViewById<RadioGroup>(R.id.sound)
        val toggle = view.findViewById<SwitchCompat>(R.id.touches)

        group.check(
            when (prefs.getInt("audio", Recorder.AUDIO_MEDIA_MIC)) {
                Recorder.AUDIO_NONE -> R.id.sound_none
                Recorder.AUDIO_MEDIA -> R.id.sound_media
                else -> R.id.sound_media_mic
            }
        )
        val canTouch = checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED
        toggle.isChecked = canTouch && prefs.getBoolean("touches", false)
        toggle.setOnCheckedChangeListener { b, on ->
            if (on && !canTouch) {
                b.isChecked = false
                // Only explain on a real user toggle, not on state restores during dismiss.
                if (dialog?.isShowing == true && b.isPressed) Toast.makeText(this, getString(R.string.touches_needs_adb, packageName), Toast.LENGTH_LONG).show()
            }
        }

        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.dialog_title)
            .setMessage(R.string.dialog_message)
            .setView(view)
            .setNegativeButton(R.string.cancel) { _, _ -> finish() }
            .setPositiveButton(R.string.start_recording) { _, _ ->
                audio = when (group.checkedRadioButtonId) {
                    R.id.sound_none -> Recorder.AUDIO_NONE
                    R.id.sound_media -> Recorder.AUDIO_MEDIA
                    else -> Recorder.AUDIO_MEDIA_MIC
                }
                touches = toggle.isChecked
                prefs.edit().putInt("audio", audio).putBoolean("touches", touches).apply()
                requestPermsThenConsent()
            }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun requestPermsThenConsent() {
        val needed = ArrayList<String>(2)
        if (audio != Recorder.AUDIO_NONE && !granted(Manifest.permission.RECORD_AUDIO))
            needed += Manifest.permission.RECORD_AUDIO
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS))
            needed += Manifest.permission.POST_NOTIFICATIONS
        if (needed.isEmpty()) requestConsent()
        else @Suppress("DEPRECATION") requestPermissions(needed.toTypedArray(), REQ_PERMS)
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        @Suppress("DEPRECATION")
        super.onRequestPermissionsResult(code, perms, results)
        if (code != REQ_PERMS) return
        if (audio != Recorder.AUDIO_NONE && !granted(Manifest.permission.RECORD_AUDIO)) {
            audio = Recorder.AUDIO_NONE
            Toast.makeText(this, R.string.mic_denied, Toast.LENGTH_SHORT).show()
        }
        requestConsent()
    }

    private fun requestConsent() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val intent = if (Build.VERSION.SDK_INT >= 34)
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        else mpm.createScreenCaptureIntent()
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(code, result, data)
        if (code == REQ_CAPTURE && result == RESULT_OK && data != null) {
            startForegroundService(
                Intent(this, RecorderService::class.java)
                    .putExtra(RecorderService.EXTRA_RESULT, result)
                    .putExtra(RecorderService.EXTRA_DATA, data)
                    .putExtra(RecorderService.EXTRA_AUDIO, audio)
                    .putExtra(RecorderService.EXTRA_TOUCHES, touches)
            )
        }
        finish()
    }

    override fun onDestroy() {
        dialog?.setOnCancelListener(null)
        dialog?.dismiss()
        dialog = null
        super.onDestroy()
    }

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private companion object {
        const val REQ_PERMS = 1
        const val REQ_CAPTURE = 2
    }
}
