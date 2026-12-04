package io.github.tivecs.pirecorder

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import java.io.FileDescriptor
import kotlin.math.roundToInt

/**
 * Records the screen (hardware video encoder fed by a VirtualDisplay) plus the sound other apps
 * play (AudioPlaybackCapture, never the microphone) into one MP4 file.
 */
class ScreenRecorder(
    private val context: Context,
    private val projection: MediaProjection,
    private val settings: RecordSettings,
    outputFd: FileDescriptor,
    private val onProjectionStopped: () -> Unit,
) {
    /** What was actually used, after fitting the settings to the device's encoder. */
    data class Info(val width: Int, val height: Int, val fps: Int, val mime: String, val audio: Boolean)

    private val sink = MuxerSink(outputFd, settings.recordAudio, settings.trimEndSeconds * 1_000_000L)
    private val callbackThread = HandlerThread("PiRecorderCallbacks").apply { start() }
    private val callbackHandler = Handler(callbackThread.looper)

    private var videoEncoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var videoThread: Thread? = null

    private var audioRecord: AudioRecord? = null
    private var audioEncoder: MediaCodec? = null
    private var audioThread: Thread? = null

    @Volatile private var stopping = false

    var info: Info? = null
        private set

    /** Set when audio could not be captured (permission missing, device refused, ...). */
    var audioWarning: String? = null
        private set

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // The user revoked capture (e.g. via the system "stop sharing" chip).
            if (!stopping) onProjectionStopped()
        }
    }

    fun start(): Info {
        val (width, height, dpi) = computeSize()
        val (mime, w, h, encoderName) = pickEncoder(width, height)

        val fps = settings.fps
        val encoder = createVideoEncoder(encoderName, mime, w, h, fps)
        videoEncoder = encoder
        inputSurface = encoder.createInputSurface()
        encoder.start()

        // Android 14+ requires a callback to be registered before creating the virtual display.
        projection.registerCallback(projectionCallback, callbackHandler)
        virtualDisplay = projection.createVirtualDisplay(
            "PiRecorder", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            inputSurface, null, callbackHandler
        )

        videoThread = Thread({ drainVideo(encoder) }, "PiRecorderVideo").apply { start() }

        var audio = false
        if (settings.recordAudio) {
            audio = try {
                startAudio()
                true
            } catch (e: Exception) {
                Log.w(TAG, "audio capture unavailable", e)
                audioWarning = when (e) {
                    is SecurityException -> "No audio: permission not granted"
                    else -> "No audio: ${e.message ?: e.javaClass.simpleName}"
                }
                releaseAudio()
                sink.audioUnavailable()
                false
            }
        }

        return Info(w, h, fps, mime, audio).also { info = it }
    }

    /**
     * Stops and finalizes. Blocks until the file is written. Returns true if the file is usable.
     * [stopRequestedUs] is when the user asked to stop (System.nanoTime() in µs); the configured
     * "cut end" is measured back from there.
     */
    fun stop(stopRequestedUs: Long = System.nanoTime() / 1000): Boolean {
        if (stopping) return false
        stopping = true

        try { videoEncoder?.signalEndOfInputStream() } catch (e: Exception) { Log.w(TAG, "EOS", e) }
        // Unblocks a pending AudioRecord.read() so the audio thread can finish its stream.
        try { audioRecord?.stop() } catch (_: Exception) {}
        audioThread?.join(3000)
        videoThread?.join(3000)

        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { projection.unregisterCallback(projectionCallback) } catch (_: Exception) {}
        releaseAudio()
        try { videoEncoder?.stop() } catch (_: Exception) {}
        try { videoEncoder?.release() } catch (_: Exception) {}
        try { inputSurface?.release() } catch (_: Exception) {}
        callbackThread.quitSafely()

        return sink.stop(stopRequestedUs)
    }

    // ---------------------------------------------------------------- video

    private data class Size(val width: Int, val height: Int, val dpi: Int)

    @Suppress("DEPRECATION")
    private fun computeSize(): Size {
        val dm = context.getSystemService(DisplayManager::class.java)
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        display.getRealMetrics(metrics)

        val screenLandscape = metrics.widthPixels > metrics.heightPixels
        val landscape = when (settings.orientation) {
            OrientationMode.AUTO -> screenLandscape
            OrientationMode.PORTRAIT -> false
            OrientationMode.LANDSCAPE -> true
        }
        val nativeShort = minOf(metrics.widthPixels, metrics.heightPixels)
        val nativeLong = maxOf(metrics.widthPixels, metrics.heightPixels)

        val (s, l) = settings.resolution.videoSize(nativeShort, nativeLong)
        val dpi = (metrics.densityDpi * s.toDouble() / nativeShort).roundToInt().coerceAtLeast(120)
        return if (landscape) Size(l, s, dpi) else Size(s, l, dpi)
    }

    private data class EncoderChoice(val mime: String, val width: Int, val height: Int, val name: String)

    /**
     * Finds a hardware encoder that supports the requested size and frame rate. If the size is too
     * large for the encoder it is scaled down step by step; HEVC falls back to H.264 if needed.
     */
    private fun pickEncoder(width: Int, height: Int): EncoderChoice {
        val mimes = if (settings.codec == Codec.HEVC)
            listOf(MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC)
        else listOf(MediaFormat.MIMETYPE_VIDEO_AVC)

        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder }
            .sortedByDescending { it.isHardwareAccelerated }

        for (mime in mimes) {
            for (ci in codecs) {
                if (mime !in ci.supportedTypes.map { it.lowercase() }) continue
                val caps = ci.getCapabilitiesForType(mime).videoCapabilities ?: continue
                var w = width
                var h = height
                repeat(12) {
                    val aw = align(w, caps.widthAlignment)
                    val ah = align(h, caps.heightAlignment)
                    val ok = caps.isSizeSupported(aw, ah) &&
                        (caps.areSizeAndRateSupported(aw, ah, settings.fps.toDouble()) ||
                            // Some encoders under-report high frame rates; accept size-only for >60.
                            settings.fps > 60)
                    if (ok) return EncoderChoice(mime, aw, ah, ci.name)
                    w = (w * 0.9).toInt()
                    h = (h * 0.9).toInt()
                }
            }
        }
        throw IllegalStateException("No video encoder supports ${width}x$height")
    }

    private fun createVideoEncoder(name: String, mime: String, w: Int, h: Int, fps: Int): MediaCodec {
        val bitrate = settings.videoBitrateMbps * 1_000_000
        fun format(extras: Boolean) = MediaFormat.createVideoFormat(mime, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            if (extras) {
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                // Drop frames above the target rate, but only when the screen is actually faster than it
                // (e.g. a 90/120 Hz panel recorded at 60 fps). Android's limiter allows only ~2 ms of
                // timing jitter, so with the screen already at the target rate it can throw away good
                // frames under load and make the video choppy.
                if (frameLimiterNeeded(fps)) setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
                // When the screen is static, still emit ~10 fps so editors see a regular timeline.
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
                if (settings.powerSavingEncoder) {
                    // Best effort instead of realtime: the codec may pick lower clocks. If it can't
                    // keep up, the *video* skips frames; the game itself is not slowed.
                    setInteger(MediaFormat.KEY_PRIORITY, 1)
                    setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
                } else {
                    setInteger(MediaFormat.KEY_PRIORITY, 0) // realtime
                }
                if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC) {
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
                } else {
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                }
            }
        }

        val codec = MediaCodec.createByCodecName(name)
        try {
            codec.configure(format(true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            Log.w(TAG, "configure with tuning failed, retrying plain", e)
            codec.reset()
            codec.configure(format(false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        return codec
    }

    private fun frameLimiterNeeded(fps: Int): Boolean {
        val refresh = context.getSystemService(DisplayManager::class.java)
            .getDisplay(Display.DEFAULT_DISPLAY).refreshRate
        return refresh > fps + 1
    }

    /** Video length (µs) and average fps actually written; valid after [stop]. */
    val videoDurationUs: Long get() = sink.videoDurationUs
    val averageFps: Double get() = sink.averageFps

    private fun drainVideo(encoder: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var eosDeadline = 0L
        try {
            while (true) {
                if (stopping && eosDeadline == 0L) eosDeadline = System.nanoTime() + 2_000_000_000L
                if (eosDeadline != 0L && System.nanoTime() > eosDeadline) break

                val idx = encoder.dequeueOutputBuffer(info, 10_000)
                when {
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> sink.addVideoTrack(encoder.outputFormat)
                    idx >= 0 -> {
                        val buf = encoder.getOutputBuffer(idx)
                        if (buf != null) sink.write(true, buf, info)
                        encoder.releaseOutputBuffer(idx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "video drain failed", e)
        }
    }

    // ---------------------------------------------------------------- audio

    @SuppressLint("MissingPermission") // checked by the caller; SecurityException is handled.
    private fun startAudio() {
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
        )
        val record = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minBuf * 2, CHUNK_BYTES * 4))
            .setAudioPlaybackCaptureConfig(config)
            .build()
        audioRecord = record
        if (record.state != AudioRecord.STATE_INITIALIZED) error("AudioRecord init failed")

        val aac = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, settings.audioBitrateKbps * 1000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK_BYTES * 2)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        encoder.configure(aac, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        audioEncoder = encoder
        encoder.start()
        record.startRecording()
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) error("AudioRecord did not start")

        audioThread = Thread({ audioLoop(record, encoder) }, "PiRecorderAudio").apply { start() }
    }

    private fun audioLoop(record: AudioRecord, encoder: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        val bytesPerFrame = 2 * CHANNELS
        var baseUs = System.nanoTime() / 1000
        var framesRead = 0L
        var lastPts = 0L
        try {
            while (!stopping) {
                val inIdx = encoder.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val buf = encoder.getInputBuffer(inIdx)!!
                    buf.clear()
                    val size = minOf(buf.capacity(), CHUNK_BYTES)
                    val read = record.read(buf, size)
                    if (read < 0 && stopping) {
                        encoder.queueInputBuffer(inIdx, 0, 0, lastPts, 0)
                        break
                    }
                    if (read < 0) {
                        encoder.queueInputBuffer(inIdx, 0, 0, lastPts, 0)
                        Log.w(TAG, "AudioRecord.read error $read")
                        break
                    }
                    val frames = read / bytesPerFrame
                    var pts = baseUs + framesRead * 1_000_000L / SAMPLE_RATE
                    val endUs = pts + frames * 1_000_000L / SAMPLE_RATE
                    // Capture can stall (e.g. nothing playing on some devices): re-anchor to the clock.
                    val nowUs = System.nanoTime() / 1000
                    if (nowUs - endUs > 200_000L) {
                        baseUs += nowUs - endUs
                        pts = baseUs + framesRead * 1_000_000L / SAMPLE_RATE
                    }
                    framesRead += frames
                    lastPts = pts
                    encoder.queueInputBuffer(inIdx, 0, read, pts, 0)
                }
                drainAudio(encoder, info, false)
            }
            // End of stream.
            val inIdx = encoder.dequeueInputBuffer(100_000)
            if (inIdx >= 0) {
                encoder.queueInputBuffer(inIdx, 0, 0, lastPts + 1, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                drainAudio(encoder, info, true)
            }
        } catch (e: Exception) {
            Log.e(TAG, "audio loop failed", e)
        }
    }

    private fun drainAudio(encoder: MediaCodec, info: MediaCodec.BufferInfo, untilEos: Boolean) {
        val deadline = System.nanoTime() + 1_000_000_000L
        while (true) {
            val idx = encoder.dequeueOutputBuffer(info, if (untilEos) 10_000 else 0)
            when {
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> sink.addAudioTrack(encoder.outputFormat)
                idx >= 0 -> {
                    val buf = encoder.getOutputBuffer(idx)
                    if (buf != null) sink.write(false, buf, info)
                    encoder.releaseOutputBuffer(idx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!untilEos || System.nanoTime() > deadline) return
            }
        }
    }

    private fun releaseAudio() {
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
        try { audioEncoder?.stop() } catch (_: Exception) {}
        try { audioEncoder?.release() } catch (_: Exception) {}
        audioEncoder = null
    }

    companion object {
        private const val TAG = "ScreenRecorder"
        private const val SAMPLE_RATE = 48_000
        private const val CHANNELS = 2
        private const val CHUNK_BYTES = 1024 * 2 * CHANNELS // one AAC frame of 16-bit stereo

        private fun even(v: Int) = v and 1.inv()
        private fun align(v: Int, a: Int) = if (a <= 1) even(v) else (v / a) * a
    }
}
