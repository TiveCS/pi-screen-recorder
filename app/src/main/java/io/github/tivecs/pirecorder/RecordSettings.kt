package io.github.tivecs.pirecorder

import android.content.Context
import android.media.MediaFormat
import kotlin.math.roundToInt

enum class Resolution(val label: String, val shortSide: Int) {
    NATIVE("native", 0),
    P1080("1080p", 1080),
    P720("720p", 720),
    P540("540p", 540);

    /** Video size as (short side, long side) for a screen of the given size, keeping its shape. */
    fun videoSize(screenShort: Int, screenLong: Int): Pair<Int, Int> {
        val short = if (shortSide <= 0) screenShort else minOf(shortSide, screenShort)
        val long = (short.toDouble() * screenLong / screenShort).roundToInt()
        return (short and 1.inv()) to (long and 1.inv())
    }
}

enum class OrientationMode(val label: String) {
    AUTO("Auto (as screen is when recording starts)"),
    PORTRAIT("Portrait"),
    LANDSCAPE("Landscape"),
}

enum class CaptureMode(val label: String) {
    GAME_ONLY("Game only (pick the game when starting)"),
    ENTIRE_SCREEN("Entire screen"),
}

enum class Codec(val label: String, val mime: String) {
    HEVC("H.265 / HEVC (smaller files)", MediaFormat.MIMETYPE_VIDEO_HEVC),
    AVC("H.264 / AVC (most compatible)", MediaFormat.MIMETYPE_VIDEO_AVC),
}

data class RecordSettings(
    val resolution: Resolution = Resolution.P1080,
    val fps: Int = 60,
    val videoBitrateMbps: Int = 8,
    val codec: Codec = Codec.HEVC,
    val orientation: OrientationMode = OrientationMode.AUTO,
    val recordAudio: Boolean = true,
    val audioBitrateKbps: Int = 128,
    /** Seconds removed from the end, so pulling down the shade to stop is not in the video. */
    val trimEndSeconds: Int = 0,
    val captureMode: CaptureMode = CaptureMode.GAME_ONLY,
    /** Experimental: don't ask the encoder for realtime priority, so it may run at lower clocks. */
    val powerSavingEncoder: Boolean = false,
) {
    /** Rough output size per minute, in megabytes (VBR, so real files are usually a bit smaller). */
    fun estimatedMbPerMinute(): Double {
        val audio = if (recordAudio) audioBitrateKbps / 1000.0 else 0.0
        return (videoBitrateMbps + audio) * 60.0 / 8.0
    }

    companion object {
        val FPS_OPTIONS = listOf(30, 60, 90, 120)
        val VIDEO_BITRATE_OPTIONS = listOf(2, 4, 6, 8, 10, 12, 16, 20, 30)
        val AUDIO_BITRATE_OPTIONS = listOf(96, 128, 192)
        val TRIM_END_OPTIONS = listOf(0, 1, 2, 3, 4, 5)

        private const val PREFS = "record_settings"

        fun load(context: Context): RecordSettings {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val d = RecordSettings()
            return RecordSettings(
                resolution = enumOr(p.getString("resolution", null), d.resolution),
                fps = p.getInt("fps", d.fps),
                videoBitrateMbps = p.getInt("videoBitrateMbps", d.videoBitrateMbps),
                codec = enumOr(p.getString("codec", null), d.codec),
                orientation = enumOr(p.getString("orientation", null), d.orientation),
                recordAudio = p.getBoolean("recordAudio", d.recordAudio),
                audioBitrateKbps = p.getInt("audioBitrateKbps", d.audioBitrateKbps),
                trimEndSeconds = p.getInt("trimEndSec", d.trimEndSeconds),
                captureMode = enumOr(p.getString("captureMode", null), d.captureMode),
                powerSavingEncoder = p.getBoolean("powerSavingEncoder", d.powerSavingEncoder),
            )
        }

        fun save(context: Context, s: RecordSettings) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("resolution", s.resolution.name)
                .putInt("fps", s.fps)
                .putInt("videoBitrateMbps", s.videoBitrateMbps)
                .putString("codec", s.codec.name)
                .putString("orientation", s.orientation.name)
                .putBoolean("recordAudio", s.recordAudio)
                .putInt("audioBitrateKbps", s.audioBitrateKbps)
                .putInt("trimEndSec", s.trimEndSeconds)
                .putString("captureMode", s.captureMode.name)
                .putBoolean("powerSavingEncoder", s.powerSavingEncoder)
                .apply()
        }

        private inline fun <reified T : Enum<T>> enumOr(name: String?, default: T): T =
            name?.let { n -> enumValues<T>().firstOrNull { it.name == n } } ?: default
    }
}
