package com.mfhoom.app

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

/**
 * Native Android Video + Audio Muxer (zero FFmpeg required).
 * Combines H.264/MP4 video track and AAC/M4A audio track into a single progressive MP4.
 */
object MediaMuxerHelper {

    private const val TAG = "MediaMuxerHelper"
    private const val BUFFER_SIZE = 1024 * 1024 // 1 MB
    private const val MIN_VALID_MP4_BYTES = 150L * 1024L

    fun muxVideoAndAudio(videoPath: String, audioPath: String, outputPath: String): Boolean {
        val videoFile = File(videoPath)
        val audioFile = File(audioPath)
        val outputFile = File(outputPath)

        if (!videoFile.exists() || !audioFile.exists()) {
            Log.e(TAG, "Missing input tracks: video=${videoFile.exists()}, audio=${audioFile.exists()}")
            return false
        }

        outputFile.parentFile?.mkdirs()

        var videoExtractor: MediaExtractor? = null
        var audioExtractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        try {
            videoExtractor = MediaExtractor().apply { setDataSource(videoPath) }
            audioExtractor = MediaExtractor().apply { setDataSource(audioPath) }

            val videoTrackIdx = findTrackIndex(videoExtractor, "video/")
            val audioTrackIdx = findTrackIndex(audioExtractor, "audio/")

            if (videoTrackIdx < 0 || audioTrackIdx < 0) {
                Log.e(TAG, "Track lookup failed: video=$videoTrackIdx, audio=$audioTrackIdx")
                return false
            }

            videoExtractor.selectTrack(videoTrackIdx)
            audioExtractor.selectTrack(audioTrackIdx)

            val videoFormat = videoExtractor.getTrackFormat(videoTrackIdx)
            val audioFormat = audioExtractor.getTrackFormat(audioTrackIdx)

            muxer = MediaMuxer(outputPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outVideoTrack = muxer.addTrack(videoFormat)
            val outAudioTrack = muxer.addTrack(audioFormat)

            muxer.start()
            muxerStarted = true

            val buffer = ByteBuffer.allocate(BUFFER_SIZE)
            val bufferInfo = MediaCodec.BufferInfo()

            copySamples(videoExtractor, muxer, outVideoTrack, buffer, bufferInfo)
            copySamples(audioExtractor, muxer, outAudioTrack, buffer, bufferInfo)

            muxer.stop()
            muxerStarted = false

            val success = outputFile.exists() && outputFile.length() > MIN_VALID_MP4_BYTES
            if (success) {
                try { videoFile.delete() } catch (_: Throwable) {}
                try { audioFile.delete() } catch (_: Throwable) {}
            } else {
                try { outputFile.delete() } catch (_: Throwable) {}
            }
            return success
        } catch (t: Throwable) {
            Log.e(TAG, "Muxing failed: ${t.message}", t)
            try { outputFile.delete() } catch (_: Throwable) {}
            return false
        } finally {
            try {
                if (muxerStarted) {
                    muxer?.stop()
                }
            } catch (_: Throwable) {}
            try { muxer?.release() } catch (_: Throwable) {}
            try { videoExtractor?.release() } catch (_: Throwable) {}
            try { audioExtractor?.release() } catch (_: Throwable) {}
        }
    }

    private fun findTrackIndex(extractor: MediaExtractor, mimePrefix: String): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(mimePrefix)) {
                return i
            }
        }
        return -1
    }

    private fun copySamples(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        muxerTrackIndex: Int,
        buffer: ByteBuffer,
        bufferInfo: MediaCodec.BufferInfo
    ) {
        var lastPts = -1L
        while (true) {
            buffer.clear()
            val sampleSize = extractor.readSampleData(buffer, 0)
            if (sampleSize < 0) break

            val sampleTime = extractor.sampleTime.coerceAtLeast(0L)
            val pts = if (lastPts >= 0L && sampleTime < lastPts) lastPts + 1L else sampleTime
            lastPts = pts

            val sampleFlags = extractor.sampleFlags
            var codecFlags = 0
            if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
            }

            bufferInfo.offset = 0
            bufferInfo.size = sampleSize
            bufferInfo.presentationTimeUs = pts
            bufferInfo.flags = codecFlags

            muxer.writeSampleData(muxerTrackIndex, buffer, bufferInfo)
            extractor.advance()
        }
    }
}
