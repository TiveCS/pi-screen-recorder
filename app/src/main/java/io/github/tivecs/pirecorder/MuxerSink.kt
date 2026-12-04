package io.github.tivecs.pirecorder

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.FileDescriptor
import java.nio.ByteBuffer

/**
 * Thread-safe wrapper around [MediaMuxer]. The muxer can only start once every expected track
 * has been added, so samples that arrive earlier are buffered (copied) until then.
 */
class MuxerSink(fd: FileDescriptor, expectAudio: Boolean) {

    private class Pending(val video: Boolean, val data: ByteBuffer, val info: MediaCodec.BufferInfo)

    private val muxer = MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private var expectAudio = expectAudio
    private var videoTrack = -1
    private var audioTrack = -1
    private var started = false
    private var stopped = false
    private var lastVideoPts = Long.MIN_VALUE
    private var lastAudioPts = Long.MIN_VALUE
    private val pending = ArrayList<Pending>()
    private var pendingBytes = 0L
    private var firstPendingVideoPts = -1L

    var videoSamples = 0L
        private set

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

        if (!started) {
            if (video) {
                if (firstPendingVideoPts < 0) firstPendingVideoPts = info.presentationTimeUs
                // Video is flowing but audio never showed up: record without sound rather than lose video.
                if (info.presentationTimeUs - firstPendingVideoPts > AUDIO_WAIT_US && expectAudio && audioTrack < 0) {
                    Log.w(TAG, "no audio format after ${AUDIO_WAIT_US / 1000} ms, continuing without audio")
                    expectAudio = false
                    maybeStart()
                    if (started) {
                        writeNow(video, buffer, info)
                        return
                    }
                }
            }
            if (pendingBytes > MAX_PENDING_BYTES) return
            val copy = ByteBuffer.allocate(info.size)
            buffer.position(info.offset)
            buffer.limit(info.offset + info.size)
            copy.put(buffer)
            copy.flip()
            val ci = MediaCodec.BufferInfo().apply {
                set(0, info.size, info.presentationTimeUs, info.flags)
            }
            pending += Pending(video, copy, ci)
            pendingBytes += info.size
            return
        }
        writeNow(video, buffer, info)
    }

    private fun writeNow(video: Boolean, buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        // MP4 requires strictly increasing timestamps per track.
        if (video) {
            if (info.presentationTimeUs <= lastVideoPts) return
            lastVideoPts = info.presentationTimeUs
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
        for (p in pending) writeNow(p.video, p.data, p.info)
        pending.clear()
        pendingBytes = 0
    }

    /** Finalizes the file. Returns true if a playable file with at least one video frame was written. */
    @Synchronized
    fun stop(): Boolean {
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
        private const val MAX_PENDING_BYTES = 32L * 1024 * 1024
        private const val AUDIO_WAIT_US = 2_000_000L
    }
}
