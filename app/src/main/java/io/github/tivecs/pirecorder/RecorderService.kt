package io.github.tivecs.pirecorder

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Foreground service that owns the MediaProjection and the [ScreenRecorder] while recording. */
class RecorderService : Service() {

    private val worker = HandlerThread("PiRecorderService").apply { start() }
    private val workerHandler = Handler(worker.looper)
    private val main = Handler(Looper.getMainLooper())

    private var projection: MediaProjection? = null
    private var recorder: ScreenRecorder? = null
    private var outputUri: Uri? = null
    private var outputPfd: ParcelFileDescriptor? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_STOP -> handleStop()
            else -> if (recorder == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun handleStart(intent: Intent) {
        // Must be in the foreground with type mediaProjection *before* getMediaProjection(),
        // and every startForegroundService() call has to be answered with startForeground().
        startForeground(
            NOTIF_RECORDING, buildRecordingNotification(SystemClock.elapsedRealtime()),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )
        if (RecorderState.status != RecorderState.Status.IDLE) return

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        @Suppress("DEPRECATION")
        val data: Intent? = intent.getParcelableExtra(EXTRA_RESULT_DATA)
        if (resultCode != Activity.RESULT_OK || data == null) {
            finish()
            return
        }

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val proj = try {
            mpm.getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            Log.e(TAG, "getMediaProjection failed", e)
            null
        }
        if (proj == null) {
            toast("Could not start screen capture")
            finish()
            return
        }
        projection = proj
        RecorderState.update(this, RecorderState.Status.RECORDING, SystemClock.elapsedRealtime())

        // Small delay so the consent dialog is gone and the screen orientation has settled
        // before the recording size (portrait/landscape) is decided.
        workerHandler.postDelayed({ startRecorder(proj) }, START_DELAY_MS)
    }

    private fun startRecorder(proj: MediaProjection) {
        if (RecorderState.status != RecorderState.Status.RECORDING || recorder != null) return
        val settings = RecordSettings.load(this)
        try {
            val (uri, pfd) = createOutput()
            outputUri = uri
            outputPfd = pfd
            val rec = ScreenRecorder(this, proj, settings, pfd.fileDescriptor) {
                main.post { handleStop() }
            }
            recorder = rec
            val info = rec.start()
            val started = SystemClock.elapsedRealtime()
            RecorderState.update(this, RecorderState.Status.RECORDING, started)
            getSystemService(NotificationManager::class.java)
                .notify(NOTIF_RECORDING, buildRecordingNotification(started, info, rec.audioWarning))
            rec.audioWarning?.let { toast(it) }
        } catch (e: Exception) {
            Log.e(TAG, "start failed", e)
            toast("Recording failed: ${e.message ?: e.javaClass.simpleName}")
            try { recorder?.stop() } catch (_: Exception) {}
            recorder = null
            discardOutput()
            main.post { finish() }
        }
    }

    private fun handleStop() {
        if (RecorderState.status != RecorderState.Status.RECORDING) {
            if (RecorderState.status == RecorderState.Status.IDLE) finish()
            return
        }
        val stopRequestedUs = System.nanoTime() / 1000
        RecorderState.update(this, RecorderState.Status.SAVING)
        workerHandler.removeCallbacksAndMessages(null)
        workerHandler.post {
            val rec = recorder
            recorder = null
            val ok = try { rec?.stop(stopRequestedUs) ?: false } catch (e: Exception) { Log.e(TAG, "stop", e); false }
            val uri = outputUri
            if (ok && uri != null) {
                val sizeBytes = try { outputPfd?.statSize ?: -1L } catch (_: Exception) { -1L }
                val summary = savedSummary(rec!!.videoDurationUs, rec.averageFps, sizeBytes)
                publishOutput(uri)
                main.post { notifySaved(uri, summary) }
            } else {
                discardOutput()
                if (rec != null) toast("Recording failed, nothing was saved")
            }
            main.post { finish() }
        }
    }

    private fun finish() {
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        RecorderState.update(this, RecorderState.Status.IDLE, 0L)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (recorder != null) {
            try { recorder?.stop() } catch (_: Exception) {}
            recorder = null
            outputUri?.let { publishOutput(it) }
        }
        try { projection?.stop() } catch (_: Exception) {}
        if (RecorderState.status != RecorderState.Status.IDLE) {
            RecorderState.update(this, RecorderState.Status.IDLE, 0L)
        }
        worker.quitSafely()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- output file (MediaStore)

    private fun createOutput(): Pair<Uri, ParcelFileDescriptor> {
        val name = "PiRec_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/$FOLDER")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values
        ) ?: error("Cannot create output file")
        val pfd = contentResolver.openFileDescriptor(uri, "rw") ?: run {
            contentResolver.delete(uri, null, null)
            error("Cannot open output file")
        }
        return uri to pfd
    }

    private fun publishOutput(uri: Uri) {
        closePfd()
        try {
            contentResolver.update(uri, ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }, null, null)
        } catch (e: Exception) {
            Log.e(TAG, "publish failed", e)
        }
        outputUri = null
    }

    private fun discardOutput() {
        closePfd()
        outputUri?.let { try { contentResolver.delete(it, null, null) } catch (_: Exception) {} }
        outputUri = null
    }

    private fun closePfd() {
        try { outputPfd?.close() } catch (_: Exception) {}
        outputPfd = null
    }

    // ---------------------------------------------------------------- notifications

    private fun ensureChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_RECORDING, "Recording", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_SAVED, "Saved recordings", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    private fun buildRecordingNotification(
        startedAt: Long,
        info: ScreenRecorder.Info? = null,
        warning: String? = null,
    ): Notification {
        ensureChannels()
        val stop = PendingIntent.getService(
            this, 1, Intent(this, RecorderService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val open = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = buildString {
            if (info != null) {
                append("${info.width}x${info.height} · ${info.fps} fps · ")
                append(if (info.mime.endsWith("hevc")) "HEVC" else "H.264")
                append(if (info.audio) " · app sound" else " · no sound")
            } else append("Starting…")
            warning?.let { append(" ($it)") }
        }
        return Notification.Builder(this, CH_RECORDING)
            .setSmallIcon(R.drawable.ic_record)
            .setContentTitle("Recording screen")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setUsesChronometer(true)
            .setWhen(System.currentTimeMillis() - (SystemClock.elapsedRealtime() - startedAt))
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    /** e.g. "1:23 · 59.8 fps avg · 62 MB (45 MB/min)". */
    private fun savedSummary(durationUs: Long, avgFps: Double, sizeBytes: Long): String {
        val totalSec = durationUs / 1_000_000L
        val parts = mutableListOf(String.format(Locale.US, "%d:%02d", totalSec / 60, totalSec % 60))
        if (avgFps > 0) parts += String.format(Locale.US, "%.1f fps avg", avgFps)
        if (sizeBytes > 0) {
            val mb = sizeBytes / 1_000_000.0
            var size = String.format(Locale.US, "%.0f MB", mb)
            if (durationUs > 10_000_000L) {
                size += String.format(Locale.US, " (%.0f MB/min)", mb * 60_000_000.0 / durationUs)
            }
            parts += size
        }
        return parts.joinToString(" · ")
    }

    private fun notifySaved(uri: Uri, summary: String) {
        ensureChannels()
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(
            this, 3, view, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(this, CH_SAVED)
            .setSmallIcon(R.drawable.ic_record)
            .setContentTitle("Recording saved · tap to play")
            .setContentText(summary)
            .setStyle(Notification.BigTextStyle().bigText("$summary\nSaved in Movies/$FOLDER"))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_SAVED, n)
    }

    private fun toast(msg: String) = main.post { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }

    companion object {
        private const val TAG = "RecorderService"
        const val ACTION_START = "io.github.tivecs.pirecorder.START"
        const val ACTION_STOP = "io.github.tivecs.pirecorder.STOP"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        const val FOLDER = "PiRecorder"

        private const val CH_RECORDING = "recording"
        private const val CH_SAVED = "saved"
        private const val NOTIF_RECORDING = 1
        private const val NOTIF_SAVED = 2
        private const val START_DELAY_MS = 400L

        fun start(context: Context, resultCode: Int, data: Intent) {
            context.startForegroundService(
                Intent(context, RecorderService::class.java)
                    .setAction(ACTION_START)
                    .putExtra(EXTRA_RESULT_CODE, resultCode)
                    .putExtra(EXTRA_RESULT_DATA, data)
            )
        }

        fun stop(context: Context) {
            context.startService(Intent(context, RecorderService::class.java).setAction(ACTION_STOP))
        }
    }
}
