package com.autismprime.animationmaker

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
 * Adds a music track to the exported video using only platform APIs:
 * any audio format the device can decode (MP3, AAC, OGG, ...) is decoded to PCM
 * and re-encoded to AAC, because the MP4 container can't hold e.g. MP3.
 */
object AudioUtils {

    private const val TIMEOUT_US = 1_000L

    /**
     * Converts the first audio track of [source] to AAC and writes it to [output],
     * cut off after [maxDurationUs].
     */
    fun transcodeToAac(context: Context, source: Uri, output: File, maxDurationUs: Long) {
        val extractor = MediaExtractor()
        extractor.setDataSource(context, source, null)
        val trackIndex = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: run {
            extractor.release()
            throw IllegalStateException("The music file has no audio")
        }
        extractor.selectTrack(trackIndex)
        val inputFormat = extractor.getTrackFormat(trackIndex)

        val decoder = MediaCodec.createDecoderByType(inputFormat.getString(MediaFormat.KEY_MIME)!!)
        decoder.configure(inputFormat, null, null, 0)
        decoder.start()

        var encoder: MediaCodec? = null
        val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerTrack = -1
        var muxerStarted = false

        var sampleRate = 0
        var bytesPerFrame = 0 // 16-bit PCM: 2 bytes per channel
        var maxBytes = Long.MAX_VALUE
        var bytesFed = 0L
        fun ptsFor(bytes: Long) = bytes / bytesPerFrame * 1_000_000L / sampleRate

        fun createEncoder(pcmFormat: MediaFormat): MediaCodec {
            sampleRate = pcmFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = pcmFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            bytesPerFrame = 2 * channels
            maxBytes = maxDurationUs * sampleRate / 1_000_000L * bytesPerFrame
            val format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels
            ).apply {
                setInteger(
                    MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC
                )
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
            }
            return MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
        }

        val decInfo = MediaCodec.BufferInfo()
        val encInfo = MediaCodec.BufferInfo()
        var extractorDone = false
        var decoderDone = false
        var encoderInputDone = false
        var encoderDone = false
        // Decoder output not yet fully copied into the encoder.
        var pendingIndex = -1
        var pending: ByteBuffer? = null

        try {
            while (!encoderDone) {
                // 1. Compressed music -> decoder
                // Once the cut-off is reached, the rest of the song isn't decoded at all.
                if (!extractorDone && !encoderInputDone) {
                    val i = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (i >= 0) {
                        val size = extractor.readSampleData(decoder.getInputBuffer(i)!!, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(
                                i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            extractorDone = true
                        } else {
                            decoder.queueInputBuffer(i, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                // 2. Decoder -> PCM
                if (pendingIndex < 0 && !decoderDone && !encoderInputDone) {
                    val o = decoder.dequeueOutputBuffer(decInfo, TIMEOUT_US)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (encoder == null) encoder = createEncoder(decoder.outputFormat)
                    } else if (o >= 0) {
                        if (encoder == null) encoder = createEncoder(decoder.outputFormat)
                        if ((decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            decoderDone = true
                        }
                        pendingIndex = o
                        pending = decoder.getOutputBuffer(o)!!.apply {
                            position(decInfo.offset)
                            limit(decInfo.offset + decInfo.size)
                        }
                    }
                }
                if (decoderDone && encoder == null) {
                    throw IllegalStateException("Could not decode the music file")
                }

                // 3. PCM -> encoder (stopping at the video's length)
                val enc = encoder
                if (enc != null && !encoderInputDone) {
                    val pcm = pending
                    if (pcm != null && (!pcm.hasRemaining() || bytesFed >= maxBytes)) {
                        decoder.releaseOutputBuffer(pendingIndex, false)
                        pendingIndex = -1
                        pending = null
                    }
                    if (bytesFed >= maxBytes || (decoderDone && pending == null)) {
                        val i = enc.dequeueInputBuffer(TIMEOUT_US)
                        if (i >= 0) {
                            enc.queueInputBuffer(
                                i, 0, 0, ptsFor(bytesFed), MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            encoderInputDone = true
                        }
                    } else if (pending != null) {
                        val i = enc.dequeueInputBuffer(TIMEOUT_US)
                        if (i >= 0) {
                            val src = pending!!
                            val dst = enc.getInputBuffer(i)!!
                            dst.clear()
                            val n = minOf(
                                src.remaining().toLong(),
                                dst.remaining().toLong(),
                                maxBytes - bytesFed
                            ).toInt()
                            val chunk = src.duplicate()
                            chunk.limit(src.position() + n)
                            dst.put(chunk)
                            src.position(src.position() + n)
                            enc.queueInputBuffer(i, 0, n, ptsFor(bytesFed), 0)
                            bytesFed += n
                        }
                    }
                }

                // 4. Encoder -> AAC file
                if (enc != null) {
                    val o = enc.dequeueOutputBuffer(encInfo, TIMEOUT_US)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        muxerTrack = muxer.addTrack(enc.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    } else if (o >= 0) {
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            encInfo.size = 0
                        }
                        if (encInfo.size > 0 && muxerStarted) {
                            val data = enc.getOutputBuffer(o)!!
                            data.position(encInfo.offset)
                            data.limit(encInfo.offset + encInfo.size)
                            muxer.writeSampleData(muxerTrack, data, encInfo)
                        }
                        enc.releaseOutputBuffer(o, false)
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encoderDone = true
                        }
                    }
                }
            }
        } finally {
            extractor.release()
            decoder.stop()
            decoder.release()
            encoder?.stop()
            encoder?.release()
            if (muxerStarted) muxer.stop()
            muxer.release()
        }
    }

    /**
     * Real length of the single-track video in [file]. Frame timestamps come from the
     * wall clock, so frames that take long to decode make it longer than frames / fps.
     */
    fun videoDurationUs(file: File, fps: Int): Long {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(file.absolutePath)
            ex.selectTrack(0)
            val first = ex.sampleTime
            var last = first
            while (ex.sampleTime >= 0) {
                last = maxOf(last, ex.sampleTime)
                ex.advance()
            }
            // The last frame is still shown for one frame duration.
            return last - first + 1_000_000L / fps
        } finally {
            ex.release()
        }
    }

    /** Combines the single video track of [video] and the single audio track of [audio]. */
    fun mux(video: File, audio: File, output: File) {
        val v = MediaExtractor().apply { setDataSource(video.absolutePath); selectTrack(0) }
        val a = MediaExtractor().apply { setDataSource(audio.absolutePath); selectTrack(0) }
        val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val vFormat = v.getTrackFormat(0)
            val aFormat = a.getTrackFormat(0)
            val vTrack = muxer.addTrack(vFormat)
            val aTrack = muxer.addTrack(aFormat)
            muxer.start()

            fun maxInput(f: MediaFormat) =
                if (f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                } else 0
            val buffer = ByteBuffer.allocate(maxOf(2 * 1024 * 1024, maxInput(vFormat), maxInput(aFormat)))
            val info = MediaCodec.BufferInfo()

            // Video timestamps come from the wall clock, so shift them to start at 0
            // like the audio; otherwise the player would delay the video.
            val vStart = v.sampleTime
            while (true) {
                val vTime = if (v.sampleTime >= 0) v.sampleTime - vStart else -1
                val aTime = a.sampleTime
                if (vTime < 0 && aTime < 0) break
                val useVideo = aTime < 0 || (vTime in 0..aTime)
                val ex = if (useVideo) v else a
                info.offset = 0
                info.size = ex.readSampleData(buffer, 0)
                info.presentationTimeUs = if (useVideo) vTime else aTime
                info.flags = if ((ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else 0
                muxer.writeSampleData(if (useVideo) vTrack else aTrack, buffer, info)
                ex.advance()
            }
            muxer.stop()
        } finally {
            muxer.release()
            v.release()
            a.release()
        }
    }
}
