package io.github.ruediste.p2psync.platform

import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecList
import android.media.MediaFormat
import android.util.Size
import androidx.annotation.OptIn
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.Mp4TimestampData
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Mp4Muxer
import java.io.File
import java.io.FileOutputStream

/** Creates an MP4 file with H.264 from single images. */
@OptIn(UnstableApi::class)
internal class AnimationEncoder private constructor(private val name: String, private val format: MediaFormat,
    private val size: Size) {

    /**
     * @param images can return the same bitmap for each one, with other content
     * @param interval between two images in microseconds
     */
    fun encode(target: File, images: Sequence<Bitmap>, interval: Long) {
        val codec = MediaCodec.createByCodecName(name)
        // the one of Android always adds the current time
        val muxer = Mp4Muxer.Builder(FileOutputStream(target)).build()
        try {
            muxer.addMetadataEntry(UNKNOWN_TIME)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            write(codec, muxer, images.iterator(), interval)
            codec.stop()
        } finally {
            codec.release()
            muxer.close()
        }
    }

    private fun write(codec: MediaCodec, muxer: Mp4Muxer, images: Iterator<Bitmap>, interval: Long) {
        val pixels = IntArray(size.width * size.height)
        val info = MediaCodec.BufferInfo()
        var time = 0L
        var track = -1
        var ended = false
        while (true) {
            val input = if (ended) -1 else codec.dequeueInputBuffer(TIMEOUT_MICROS)
            if (input >= 0) {
                if (images.hasNext()) {
                    images.next().getPixels(pixels, 0, size.width, 0, 0, size.width, size.height)
                    fill(checkNotNull(codec.getInputImage(input)), pixels)
                    codec.queueInputBuffer(input, 0, size.width * size.height * 3 / 2, time, 0)
                    time += interval
                } else {
                    codec.queueInputBuffer(input, 0, 0, time, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    ended = true
                }
            }
            val output = codec.dequeueOutputBuffer(info, TIMEOUT_MICROS)
            if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                track = muxer.addTrack(MediaFormatUtil.createFormatFromMediaFormat(codec.outputFormat))
            } else if (output >= 0) {
                // the configuration is part of the format
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0)
                    muxer.writeSampleData(track, checkNotNull(codec.getOutputBuffer(output)),
                        BufferInfo(info.presentationTimeUs, info.size, info.flags))
                codec.releaseOutputBuffer(output, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0)
                    return
            }
        }
    }

    /** Converts to BT.601 with limited range. The colors have half of the resolution. */
    private fun fill(image: Image, pixels: IntArray) {
        val (luma, blue, red) = image.planes
        for (y in 0 until size.height) {
            for (x in 0 until size.width) {
                val color = pixels[y * size.width + x]
                val r = color shr 16 and 0xFF
                val g = color shr 8 and 0xFF
                val b = color and 0xFF
                luma.buffer.put(y * luma.rowStride + x * luma.pixelStride, (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).toByte())
                if (x % 2 == 0 && y % 2 == 0) {
                    blue.buffer.put(y / 2 * blue.rowStride + x / 2 * blue.pixelStride,
                        (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).toByte())
                    red.buffer.put(y / 2 * red.rowStride + x / 2 * red.pixelStride,
                        (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).toByte())
                }
            }
        }
    }

    companion object {
        private const val TIMEOUT_MICROS = 10_000L
        private const val FRAMES_PER_SECOND = 25
        /** Without it, the current time would be stored. */
        val UNKNOWN_TIME = Mp4TimestampData(0, 0)

        /** `null` if the phone has no encoder for this size, which has to be even. */
        fun create(size: Size): AnimationEncoder? {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.width, size.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, (size.width * size.height * 6).coerceIn(500_000, 12_000_000))
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT601_PAL)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            }
            // must not contain the frame rate, see the description of the function
            val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format) ?: return null
            format.setInteger(MediaFormat.KEY_FRAME_RATE, FRAMES_PER_SECOND)
            return AnimationEncoder(name, format, size)
        }
    }
}
