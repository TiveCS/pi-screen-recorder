package io.github.tivecs.pirecorder

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle

/**
 * Invisible activity that asks for the missing runtime permissions and then shows the system
 * screen-capture consent dialog. Used both by the main screen and the Quick Settings tile.
 */
class ProjectionRequestActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        if (RecorderState.status != RecorderState.Status.IDLE) {
            finish()
            return
        }
        val missing = buildList {
            if (RecordSettings.load(this@ProjectionRequestActivity).recordAudio &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
            ) add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missing.isEmpty()) requestCapture() else requestPermissions(missing.toTypedArray(), REQ_PERMS)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        // Continue either way: without RECORD_AUDIO the video is recorded without sound.
        if (requestCode == REQ_PERMS) requestCapture()
    }

    private fun requestCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val mode = RecordSettings.load(this).captureMode
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            val config = when (mode) {
                // Lets the user pick "A single app" (only the game is recorded: the notification
                // shade, Control Center and other overlays are not in the video) if the phone offers it.
                CaptureMode.GAME_ONLY -> MediaProjectionConfig.createConfigForUserChoice()
                CaptureMode.ENTIRE_SCREEN -> MediaProjectionConfig.createConfigForDefaultDisplay()
            }
            mpm.createScreenCaptureIntent(config)
        } else {
            mpm.createScreenCaptureIntent()
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_CAPTURE)
    }

    @Deprecated("Platform Activity API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE && resultCode == RESULT_OK && data != null) {
            RecorderService.start(this, resultCode, data)
        }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    companion object {
        private const val REQ_PERMS = 1
        private const val REQ_CAPTURE = 2
    }
}
