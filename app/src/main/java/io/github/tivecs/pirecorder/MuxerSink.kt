package io.github.tivecs.pirecorder

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.FileDescriptor
import java.nio.ByteBuffer

/**
 * Thread-safe wrapper around [MediaMuxer].
 *
 * When [trimEndUs] > 0, every encoded sample is held in memory for that long before it is written. When recording
 * stops, whatever was captured during that last stretch is dropped, so the moment the user pulls
 * down the notification shade / Control Center to stop never ends up in the video.
 * The same queue also holds samples until the muxer can start (all tracks known). With no trim,
 * samples are written directly from the encoder's buffers once the muxer runs.
 *
 * All timestamps are in microseconds of [System.nanoTime] (the clock both encoders use).
 */
class MuxerSink(fd: FileDescriptor, expectAudio: Boolean, private val trimEndUs: Long) {

    private class Sample(val video: Boolean, val data: ByteBuffer, val info: MediaCodec.BufferInfo)

    private val muxer = MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private var expectAudio = expectAudio
    private var videoTrack = -1
    private var audioTrack = -1
    private var started = false
    private var stopped = false
    private var lastVideoPts = Long.MIN_VALUE
    private var lastAudioPts = Long.MIN_VALUE
    private var firstVideoPts = -1L
    private val held = ArrayDeque<Sample>()
    private var heldBytes = 0L

    var videoSamples = 0L
        private set
    private var firstWrittenVideoPts = -1L

    /** Length of the written video in µs (first to last frame). */
    val videoDurationUs: Long
        get() = if (videoSamples < 2) 0L else lastVideoPts - firstWrittenVideoPts

    /** Average frames per second actually written to the file. */
    val averageFps: Double
        get() = if (videoDurationUs <= 0) 0.0 else (videoSamples - 1) * 1_000_000.0 / videoDurationUs

    @Synchronized
    fun addVideoTrack(format: MediaFormat) {
        if (videoTrack >= 0) return
        videoTrack = muxer.addTrack(format)
        maybeStart()
    }

    @Synchronized
    fun addAudioTrack(format: MediaFormat) {
        if (audioTrack >= 0 || !expectAudio) return
        audioTrack = muxer.addTrack(format)
        maybeStart()
    }

    /** Called when audio capture could not be set up, so the muxer does not wait for it. */
    @Synchronized
    fun audioUnavailable() {
        expectAudio = false
        maybeStart()
    }

    @Synchronized
    fun write(video: Boolean, buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (stopped || info.size <= 0) return
        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) return
        if (!video && !expectAudio) return

        if (video && firstVideoPts < 0) firstVideoPts = info.presentationTimeUs
        if (!started && video && expectAudio && audioTrack < 0 &&
            info.presentationTimeUs - firstVideoPts > AUDIO_WAIT_US
        ) {
            // Video is flowing but audio never showed up: record without sound rather than lose video.
            Log.w(TAG, "no audio format after ${AUDIO_WAIT_US / 1000} ms, continuing without audio")
            expectAudio = false
            maybeStart()
        }
        if (heldBytes > MAX_HELD_BYTES) {
            if (!started) return // muxer cannot start; don't grow without bound
            flushUpTo(Long.MAX_VALUE) // should not happen with sane bitrates; keep memory bounded
        }

        if (started && trimEndUs == 0L) {
            // Nothing to cut: write straight from the encoder's buffer, no copy, no garbage.
            if (held.isNotEmpty()) flushUpTo(Long.MAX_VALUE)
            writeNow(video, buffer, info)
            return
        }

        val copy = ByteBuffer.allocate(info.size)
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        copy.put(buffer)
        copy.flip()
        val ci = MediaCodec.BufferInfo().apply { set(0, info.size, info.presentationTimeUs, info.flags) }
        held.addLast(Sample(video, copy, ci))
        heldBytes += info.size

        if (started) flushUpTo(System.nanoTime() / 1000 - trimEndUs)
    }

    private fun flushUpTo(maxPtsUs: Long) {
        while (held.isNotEmpty() && held.first().info.presentationTimeUs <= maxPtsUs) {
            val s = held.removeFirst()
            heldBytes -= s.info.size
            writeNow(s.video, s.data, s.info)
        }
    }

    private fun writeNow(video: Boolean, buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        // MP4 requires strictly increasing timestamps per track.
        if (video) {
            if (info.presentationTimeUs <= lastVideoPts) return
            lastVideoPts = info.presentationTimeUs
            if (firstWrittenVideoPts < 0) firstWrittenVideoPts = info.presentationTimeUs
            muxer.writeSampleData(videoTrack, buffer, info)
            videoSamples++
        } else {
            if (audioTrack < 0 || info.presentationTimeUs <= lastAudioPts) return
            lastAudioPts = info.presentationTimeUs
            muxer.writeSampleData(audioTrack, buffer, info)
        }
    }

    private fun maybeStart() {
        if (started || videoTrack < 0) return
        if (expectAudio && audioTrack < 0) return
        muxer.start()
        started = true
    }

    /**
     * Finalizes the file, dropping everything captured after `stopRequestedUs - trimEndUs`
     * (but always keeping at least the first second). Returns true if the file is playable.
     */
    @Synchronized
    fun stop(stopRequestedUs: Long): Boolean {
        if (stopped) return false
        stopped = true
        var ok = false
        try {
            if (!started && videoTrack >= 0) {
                // Very short recording where audio never started: keep the video.
                expectAudio = false
                maybeStart()
            }
            if (started) {
                var cutoff = stopRequestedUs - trimEndUs
                if (firstVideoPts >= 0) cutoff = maxOf(cutoff, firstVideoPts + MIN_KEEP_US)
                flushUpTo(cutoff)
                held.clear()
                muxer.stop()
                ok = videoSamples > 0
            }
        } catch (e: Exception) {
            Log.e(TAG, "muxer stop failed", e)
        } finally {
            try { muxer.release() } catch (_: Exception) {}
        }
        return ok
    }

    companion object {
        private const val TAG = "MuxerSink"
        private const val MAX_HELD_BYTES = 64L * 1024 * 1024
        private const val AUDIO_WAIT_US = 2_000_000L
        private const val MIN_KEEP_US = 1_000_000L
    }
}
