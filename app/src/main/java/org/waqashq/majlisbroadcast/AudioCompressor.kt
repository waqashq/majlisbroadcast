package org.waqashq.majlisbroadcast

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import java.io.File
import java.nio.ByteBuffer

/**
 * Phase 11t: makes a smaller copy of a recording to share, at the user's
 * request -- a two-hour majlis is ~60MB at the broadcast bitrate, which is
 * awkward over WhatsApp and slow on a phone connection.
 *
 * Unlike [AdtsAudio]'s editing (which copies frames untouched), shrinking
 * the file genuinely has to decode and re-encode, so this runs on a
 * background thread with progress and a cancel flag. Output is .m4a rather
 * than raw .aac: the same AAC audio in an MP4 container, which messaging
 * apps and players handle far more reliably, and which carries a real
 * duration so the receiving app shows a sensible length.
 *
 * The result goes to the app's cache, never into the recordings list.
 */
object AudioCompressor {

    /** Offered in the share sheet. Speech stays clear well below the broadcast rate. */
    enum class Quality(val bitRate: Int, val labelRes: Int) {
        MEDIUM(32_000, R.string.share_compress_medium),
        SMALL(24_000, R.string.share_compress_small)
    }

    /**
     * Non-blocking: each codec call returns immediately if it has nothing
     * ready, and the loop sleeps 1ms only when a whole pass did nothing.
     * Waiting 10ms per call instead cost an idle wait on every stage and
     * roughly halved the throughput on a long recording.
     */
    private const val TIMEOUT_US = 0L
    /** Where compressed copies live; matches res/xml/file_paths.xml. */
    private const val CACHE_DIR = "shared"

    class Cancelled : Exception()

    /**
     * Decodes [source] and re-encodes it at [quality], returning the new
     * file. [onProgress] gets 0..100. Throws [Cancelled] if [isCancelled]
     * flips, and leaves no partial file behind.
     */
    fun compress(
        context: Context,
        source: Uri,
        baseName: String,
        quality: Quality,
        /** Used when the source container carries no duration (raw ADTS never does). */
        durationMsHint: Long,
        isCancelled: () -> Boolean,
        onProgress: (Int) -> Unit
    ): File {
        val dir = File(context.cacheDir, CACHE_DIR).apply { mkdirs() }
        // One compressed copy per recording+quality: re-sharing the same
        // thing twice shouldn't fill the cache with duplicates.
        val target = File(dir, "${baseName}_${quality.bitRate / 1000}k.m4a")
        if (target.exists()) target.delete()

        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            extractor.setDataSource(context, source, null)
            var trackIndex = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                if (format.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    trackIndex = i
                    inputFormat = format
                    break
                }
            }
            val format = inputFormat ?: throw IllegalStateException("no audio track")
            extractor.selectTrack(trackIndex)

            val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            // Raw ADTS carries no duration; fall back to the file size at the
            // source bitrate so progress still moves sensibly.
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION)
            } else {
                durationMsHint * 1000
            }

            decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!).apply {
                configure(format, null, null, 0)
                start()
            }

            val outFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, quality.bitRate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(outFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }

            muxer = MediaMuxer(target.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var muxTrack = -1

            val decoderInfo = MediaCodec.BufferInfo()
            val encoderInfo = MediaCodec.BufferInfo()
            var extractorDone = false
            var decoderDone = false
            var encoderDone = false
            var pendingPcm: ByteBuffer? = null
            var pendingPcmTimeUs = 0L
            var encodedUs = 0L
            var lastProgress = -1

            while (!encoderDone) {
                if (isCancelled()) throw Cancelled()
                var didWork = false

                // --- feed the decoder from the file ---
                if (!extractorDone) {
                    val inIndex = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIndex >= 0) {
                        val buffer = decoder.getInputBuffer(inIndex)!!
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)

                            didWork = true
                            extractorDone = true
                        } else {
                            decoder.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()

                            didWork = true
                        }
                    }
                }

                // --- decoder -> PCM, held until the encoder has room ---
                if (pendingPcm == null && !decoderDone) {
                    val outIndex = decoder.dequeueOutputBuffer(decoderInfo, TIMEOUT_US)
                    if (outIndex >= 0) {
                        if (decoderInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) decoderDone = true
                        if (decoderInfo.size > 0) {
                            val buffer = decoder.getOutputBuffer(outIndex)!!
                            val copy = ByteBuffer.allocate(decoderInfo.size)
                            buffer.position(decoderInfo.offset)
                            buffer.limit(decoderInfo.offset + decoderInfo.size)
                            copy.put(buffer)
                            copy.flip()
                            pendingPcm = copy
                            pendingPcmTimeUs = decoderInfo.presentationTimeUs
                        }
                        decoder.releaseOutputBuffer(outIndex, false)

                        didWork = true
                    }
                }

                // --- PCM -> encoder ---
                val pcm = pendingPcm
                if (pcm != null || decoderDone) {
                    val inIndex = encoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIndex >= 0) {
                        if (pcm != null) {
                            val buffer = encoder.getInputBuffer(inIndex)!!
                            buffer.clear()
                            val size = minOf(pcm.remaining(), buffer.capacity())
                            val slice = pcm.slice()
                            slice.limit(size)
                            buffer.put(slice)
                            encoder.queueInputBuffer(inIndex, 0, size, pendingPcmTimeUs, 0)
                            pcm.position(pcm.position() + size)
                            if (!pcm.hasRemaining()) pendingPcm = null
                        } else {
                            encoder.queueInputBuffer(inIndex, 0, 0, pendingPcmTimeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        }
                        didWork = true
                    }
                }

                // --- encoder -> muxer ---
                val outIndex = encoder.dequeueOutputBuffer(encoderInfo, TIMEOUT_US)
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        muxTrack = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        muxerStarted = true

                        didWork = true
                    }
                    outIndex >= 0 -> {
                        val buffer = encoder.getOutputBuffer(outIndex)!!
                        val isConfig = encoderInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (encoderInfo.size > 0 && !isConfig && muxerStarted) {
                            buffer.position(encoderInfo.offset)
                            buffer.limit(encoderInfo.offset + encoderInfo.size)
                            muxer.writeSampleData(muxTrack, buffer, encoderInfo)
                            encodedUs = encoderInfo.presentationTimeUs
                            if (durationUs > 0) {
                                val percent = ((encodedUs * 100) / durationUs).toInt().coerceIn(0, 100)
                                if (percent != lastProgress) {
                                    lastProgress = percent
                                    onProgress(percent)
                                }
                            }
                        }
                        if (encoderInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) encoderDone = true
                        encoder.releaseOutputBuffer(outIndex, false)

                        didWork = true
                    }
                }

                // Every stage returned empty-handed: give the codecs a
                // moment rather than spinning a core flat out.
                if (!didWork) Thread.sleep(1)
            }
            onProgress(100)
            return target
        } catch (t: Throwable) {
            // Never leave a half-written file to be shared by mistake.
            target.delete()
            throw t
        } finally {
            try { if (muxerStarted) muxer?.stop() } catch (_: Throwable) {}
            try { muxer?.release() } catch (_: Throwable) {}
            try { decoder?.stop() } catch (_: Throwable) {}
            try { decoder?.release() } catch (_: Throwable) {}
            try { encoder?.stop() } catch (_: Throwable) {}
            try { encoder?.release() } catch (_: Throwable) {}
            try { extractor.release() } catch (_: Throwable) {}
        }
    }

    /** Rough size of the compressed copy, for the share dialog's labels. */
    fun estimateBytes(durationMs: Long, quality: Quality): Long =
        (durationMs / 1000.0 * quality.bitRate / 8).toLong()

    /**
     * Drops compressed copies older than [maxAgeMs]; called when the
     * Recordings screen opens.
     *
     * Deliberately age-based rather than "delete everything on resume":
     * coming back from the share sheet IS a resume, and some apps read the
     * shared file lazily (or let you retry a failed send), so deleting it
     * the moment the chooser closes can hand the other app an empty file.
     * A few hours is long enough for any send to finish and short enough
     * that these never pile up.
     */
    fun clearOldCache(context: Context, maxAgeMs: Long = 6 * 60 * 60 * 1000L) {
        try {
            val cutoff = System.currentTimeMillis() - maxAgeMs
            File(context.cacheDir, CACHE_DIR).listFiles()?.forEach {
                if (it.lastModified() < cutoff) it.delete()
            }
        } catch (_: Throwable) {
        }
    }
}
