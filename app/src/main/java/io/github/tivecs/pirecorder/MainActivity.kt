package io.github.tivecs.pirecorder

import android.annotation.TargetApi
import android.app.Activity
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.Display
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var settings: RecordSettings
    private lateinit var recordButton: Button
    private lateinit var estimate: TextView
    private var startedFromHere = false

    private val stateListener: (RecorderState.Status) -> Unit = { status ->
        updateButton(status)
        if (status == RecorderState.Status.RECORDING && startedFromHere) {
            startedFromHere = false
            // Get out of the way so the game is on screen.
            moveTaskToBack(true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        settings = RecordSettings.load(this)

        recordButton = findViewById(R.id.record_button)
        estimate = findViewById(R.id.estimate)
        findViewById<TextView>(R.id.screen_info).text = screenInfo()

        val hevc = hasEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC)
        val codecs = if (hevc) Codec.entries else listOf(Codec.AVC)
        if (!hevc && settings.codec == Codec.HEVC) settings = settings.copy(codec = Codec.AVC)

        val (screenShort, screenLong) = screenSize()
        val resolutionLabels = Resolution.entries.map {
            val (s, l) = it.videoSize(screenShort, screenLong)
            "$s × $l (${it.label})"
        }
        bind(R.id.resolution, resolutionLabels, Resolution.entries.indexOf(settings.resolution)) {
            settings = settings.copy(resolution = Resolution.entries[it])
        }
        bind(R.id.fps, RecordSettings.FPS_OPTIONS.map { "$it fps" }, RecordSettings.FPS_OPTIONS.indexOf(settings.fps)) {
            settings = settings.copy(fps = RecordSettings.FPS_OPTIONS[it])
        }
        bind(
            R.id.bitrate, RecordSettings.VIDEO_BITRATE_OPTIONS.map { "$it Mbps" },
            RecordSettings.VIDEO_BITRATE_OPTIONS.indexOf(settings.videoBitrateMbps)
        ) {
            settings = settings.copy(videoBitrateMbps = RecordSettings.VIDEO_BITRATE_OPTIONS[it])
        }
        bind(R.id.codec, codecs.map { it.label }, codecs.indexOf(settings.codec)) {
            settings = settings.copy(codec = codecs[it])
        }
        bind(R.id.orientation, OrientationMode.entries.map { it.label }, OrientationMode.entries.indexOf(settings.orientation)) {
            settings = settings.copy(orientation = OrientationMode.entries[it])
        }
        bind(
            R.id.audio_bitrate, RecordSettings.AUDIO_BITRATE_OPTIONS.map { "$it kbps" },
            RecordSettings.AUDIO_BITRATE_OPTIONS.indexOf(settings.audioBitrateKbps)
        ) {
            settings = settings.copy(audioBitrateKbps = RecordSettings.AUDIO_BITRATE_OPTIONS[it])
        }

        val captureRow = findViewById<View>(R.id.capture_mode_row)
        if (Build.VERSION.SDK_INT >= 34) {
            bind(R.id.capture_mode, CaptureMode.entries.map { it.label }, CaptureMode.entries.indexOf(settings.captureMode)) {
                settings = settings.copy(captureMode = CaptureMode.entries[it])
            }
        } else {
            captureRow.visibility = View.GONE // single-app recording needs Android 14+
        }

        bind(
            R.id.trim_end,
            RecordSettings.TRIM_END_OPTIONS.map { if (it == 0) "Off" else "Last $it s" },
            RecordSettings.TRIM_END_OPTIONS.indexOf(settings.trimEndSeconds)
        ) {
            settings = settings.copy(trimEndSeconds = RecordSettings.TRIM_END_OPTIONS[it])
        }

        val powerSwitch = findViewById<Switch>(R.id.power_saving)
        powerSwitch.isChecked = settings.powerSavingEncoder
        powerSwitch.setOnCheckedChangeListener { _, checked ->
            settings = settings.copy(powerSavingEncoder = checked)
            changed()
        }

        val audioSwitch = findViewById<Switch>(R.id.audio)
        val audioBitrateRow = findViewById<View>(R.id.audio_bitrate_row)
        audioSwitch.isChecked = settings.recordAudio
        audioBitrateRow.visibility = if (settings.recordAudio) View.VISIBLE else View.GONE
        audioSwitch.setOnCheckedChangeListener { _, checked ->
            settings = settings.copy(recordAudio = checked)
            audioBitrateRow.visibility = if (checked) View.VISIBLE else View.GONE
            changed()
        }

        recordButton.setOnClickListener {
            when (RecorderState.status) {
                RecorderState.Status.IDLE -> {
                    startedFromHere = true
                    startActivity(Intent(this, ProjectionRequestActivity::class.java))
                }
                RecorderState.Status.RECORDING -> RecorderService.stop(this)
                RecorderState.Status.SAVING -> Unit
            }
        }

        val addTile = findViewById<Button>(R.id.add_tile)
        if (Build.VERSION.SDK_INT >= 33) {
            addTile.setOnClickListener { requestAddTile() }
        } else {
            addTile.visibility = View.GONE
        }

        changed()
    }

    override fun onStart() {
        super.onStart()
        RecorderState.addListener(stateListener)
        updateButton(RecorderState.status)
    }

    override fun onStop() {
        RecorderState.removeListener(stateListener)
        super.onStop()
    }

    private fun bind(id: Int, items: List<String>, selected: Int, onSelect: (Int) -> Unit) {
        val spinner = findViewById<Spinner>(id)
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, items).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spinner.setSelection(selected.coerceAtLeast(0), false)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                onSelect(position)
                changed()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun changed() {
        RecordSettings.save(this, settings)
        estimate.text = getString(R.string.estimate, settings.estimatedMbPerMinute())
    }

    private fun updateButton(status: RecorderState.Status) {
        recordButton.text = when (status) {
            RecorderState.Status.IDLE -> getString(R.string.start)
            RecorderState.Status.RECORDING -> getString(R.string.stop)
            RecorderState.Status.SAVING -> getString(R.string.saving)
        }
        recordButton.isEnabled = status != RecorderState.Status.SAVING
    }

    @TargetApi(33)
    private fun requestAddTile() {
        val sbm = getSystemService(StatusBarManager::class.java)
        sbm.requestAddTileService(
            ComponentName(this, RecordTileService::class.java),
            getString(R.string.tile_label),
            Icon.createWithResource(this, R.drawable.ic_record),
            mainExecutor
        ) { result ->
            if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) {
                Toast.makeText(this, R.string.tile_already_added, Toast.LENGTH_SHORT).show()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun screenSize(): Pair<Int, Int> {
        val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val m = DisplayMetrics()
        display.getRealMetrics(m)
        return minOf(m.widthPixels, m.heightPixels) to maxOf(m.widthPixels, m.heightPixels)
    }

    @Suppress("DEPRECATION")
    private fun screenInfo(): String {
        val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val m = DisplayMetrics()
        display.getRealMetrics(m)
        val short = minOf(m.widthPixels, m.heightPixels)
        val long = maxOf(m.widthPixels, m.heightPixels)
        val maxHz = display.supportedModes.maxOfOrNull { it.refreshRate } ?: display.refreshRate
        return getString(R.string.screen_info, short, long, display.refreshRate.toInt(), maxHz.toInt())
    }

    private fun hasEncoder(mime: String) =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { ci ->
            ci.isEncoder && ci.supportedTypes.any { it.equals(mime, ignoreCase = true) }
        }
}
