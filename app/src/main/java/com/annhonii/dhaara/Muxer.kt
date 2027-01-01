package com.annhonii.dhaara

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import com.annhonii.dhaara.engine.PausedException
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** Joins the video and audio tracks without re-encoding, using Android's own muxer (no ffmpeg). */
fun mux(inputs: List<File>, output: File, container: String, cancelled: AtomicBoolean) {
    val format = if (container == "webm") MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
    else MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
    val muxer = MediaMuxer(output.path, format)
    val extractors = ArrayList<MediaExtractor>()
    try {
        var bufferSize = 2 * 1024 * 1024
        val tracks = inputs.map { file ->
            val extractor = MediaExtractor().also { extractors.add(it) }
            extractor.setDataSource(file.path)
            extractor.selectTrack(0)
            val trackFormat = extractor.getTrackFormat(0)
            if (trackFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                bufferSize = maxOf(bufferSize, trackFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
            }
            extractor to muxer.addTrack(trackFormat)
        }
        muxer.start()
        val buffer = ByteBuffer.allocateDirect(maxOf(bufferSize, 8 * 1024 * 1024))
        val info = MediaCodec.BufferInfo()
        val live = tracks.toMutableList()
        while (live.isNotEmpty()) {
            if (cancelled.get()) throw PausedException()
            // Write whichever track is behind, so audio and video stay interleaved.
            val next = live.minBy { it.first.sampleTime }
            val size = next.first.readSampleData(buffer, 0)
            if (size < 0) {
                live.remove(next)
                continue
            }
            val key = next.first.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
            info.set(0, size, next.first.sampleTime, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
            muxer.writeSampleData(next.second, buffer, info)
            next.first.advance()
        }
        muxer.stop()
    } finally {
        extractors.forEach { it.release() }
        muxer.release()
    }
}
