package io.github.ruediste.p2psync.platform

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.media.ExifInterface
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import android.util.Size
import com.github.ruediste.p2psync.photo.JpegReduction
import com.github.ruediste.p2psync.photo.PhotoData
import com.github.ruediste.p2psync.photo.PhotoFormat
import com.github.ruediste.p2psync.photo.PhotoSource
import com.github.ruediste.p2psync.photo.PhotoSource.Conversion
import com.github.ruediste.p2psync.photo.PhotoSource.Metadata
import com.github.ruediste.p2psync.photo.PhotoSource.UnreadablePhotoException
import io.github.ruediste.p2psync.P2pSyncApp
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Optional
import kotlin.math.max
import kotlin.math.roundToInt

/** Lets the media functions of Android read a file which is not accessible by its path. */
internal class PhotoDataSource(private val data: PhotoData) : MediaDataSource() {
    override fun getSize() = data.size()

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position >= data.size())
            return -1
        val part = data.read(position, size)
        part.copyInto(buffer, offset)
        return part.size
    }

    override fun close() {}
}

/** Reads photos and videos using the decoders of Android. */
class AndroidPhotoSource(private val context: Context) : PhotoSource {
    override fun canDecode(format: PhotoFormat): Boolean = when (format) {
        PhotoFormat.JPEG, PhotoFormat.PNG, PhotoFormat.WEBP -> true
        PhotoFormat.HEIC -> ImageDecoder.isMimeTypeSupported("image/heic")
        PhotoFormat.AVIF -> ImageDecoder.isMimeTypeSupported("image/avif")
        PhotoFormat.MP4 -> true
    }

    /** The decoders of Android throw various exceptions for damaged files. */
    private fun <T> reading(block: () -> T): T = try {
        block()
    } catch (e: Exception) {
        throw UnreadablePhotoException(e.toString(), e)
    }

    override fun readMetadata(format: PhotoFormat, data: PhotoData): Metadata = reading {
        if (format == PhotoFormat.MP4) withVideo(data, ::videoMetadata) else photoMetadata(data)
    }

    override fun convert(data: PhotoData, name: String, mayCompress: Boolean, target: OutputStream): Conversion =
        PhotoConverter(context, this).convert(data, mayCompress, target)

    override fun reduction(): Optional<JpegReduction.Platform> =
        if (PhotoEncoder.available) Optional.of(PhotoReductionPlatform(context)) else Optional.empty()

    override fun createPreview(format: PhotoFormat, data: PhotoData, maxPixels: Int): ByteArray = reading {
        val bitmap = if (format == PhotoFormat.MP4) withVideo(data) { videoFrame(it, maxPixels) }
            else withDescriptor(data) { decode(it, maxPixels) }
        try {
            val out = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, QUALITY, out)) { "The preview could not be encoded" }
            out.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    // ------------------------------------------------------------------
    // Photos
    // ------------------------------------------------------------------

    /** Lets a function of Android read directly from the storage, whatever the size of the file is. */
    internal fun <T> withDescriptor(data: PhotoData, block: (ParcelFileDescriptor) -> T): T {
        val thread = HandlerThread("photo").apply { start() }
        try {
            val callback = object : ProxyFileDescriptorCallback() {
                override fun onGetSize() = data.size()

                override fun onRead(offset: Long, size: Int, target: ByteArray): Int = try {
                    val part = data.read(offset, size)
                    part.copyInto(target)
                    part.size
                } catch (e: Throwable) {
                    // this is a thread of its own, so the app would end, for example without enough memory
                    Log.i(P2pSyncApp.TAG, "Reading a photo failed", e)
                    throw ErrnoException("read", OsConstants.EIO)
                }

                override fun onRelease() {}
            }
            return context.getSystemService(StorageManager::class.java).openProxyFileDescriptor(
                ParcelFileDescriptor.MODE_READ_ONLY, callback, Handler(thread.looper)).use(block)
        } finally {
            thread.quitSafely()
        }
    }

    /** The orientation is applied by the decoder. */
    private fun decode(descriptor: ParcelFileDescriptor, maxPixels: Int): Bitmap {
        val source = ImageDecoder.createSource {
            AssetFileDescriptor(descriptor.dup(), 0, AssetFileDescriptor.UNKNOWN_LENGTH)
        }
        return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val size = limit(info.size, maxPixels)
            decoder.setTargetSize(size.width, size.height)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            // JPEG files have no transparency
            decoder.setPostProcessor { canvas ->
                canvas.drawColor(android.graphics.Color.WHITE, android.graphics.BlendMode.DST_OVER)
                android.graphics.PixelFormat.OPAQUE
            }
        }
    }

    private fun limit(size: Size, maxPixels: Int): Size {
        val scale = minOf(1.0, maxPixels.toDouble() / max(size.width, size.height))
        return Size(max(1, (size.width * scale).roundToInt()), max(1, (size.height * scale).roundToInt()))
    }

    private fun photoMetadata(data: PhotoData): Metadata {
        var size: Size? = null
        withDescriptor(data) { descriptor ->
            val source = ImageDecoder.createSource {
                AssetFileDescriptor(descriptor.dup(), 0, AssetFileDescriptor.UNKNOWN_LENGTH)
            }
            // only the header is needed, but there is no function which reads nothing else
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                size = info.size
                val small = limit(info.size, 16)
                decoder.setTargetSize(small.width, small.height)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }.recycle()
        }
        val exif = try {
            withDescriptor(data) { descriptor ->
                val exif = ExifInterface(descriptor.fileDescriptor)
                exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) to
                        exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL)
            }
        } catch (e: Exception) {
            Log.i(P2pSyncApp.TAG, "The metadata of a photo cannot be read", e)
            null to null
        }
        val offset = exif.second?.let { runCatching { ZoneOffset.of(it.trim()) }.getOrNull() }
        val time = exif.first?.let { runCatching { LocalDateTime.parse(it.trim(), EXIF_TIME) }.getOrNull() }
        // without a time zone, the photo is assumed to be taken where the phone is
        val takenAt = time?.atZone(offset ?: ZoneId.systemDefault())?.toInstant()?.toEpochMilli()
        val dimensions = checkNotNull(size)
        return Metadata(dimensions.width, dimensions.height, takenAt,
            if (takenAt == null) null else offset?.let { it.totalSeconds / 60 }, 0)
    }

    // ------------------------------------------------------------------
    // Videos
    // ------------------------------------------------------------------

    internal fun <T> withVideo(data: PhotoData, block: (MediaMetadataRetriever) -> T): T =
        MediaMetadataRetriever().use { retriever ->
            retriever.setDataSource(PhotoDataSource(data))
            block(retriever)
        }

    /** As shown, thus with the rotation applied. */
    private fun videoSize(retriever: MediaMetadataRetriever): Size {
        fun number(key: Int) = retriever.extractMetadata(key)?.toIntOrNull() ?: 0
        val width = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
        val height = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
        return if (number(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) % 180 == 0) Size(width, height)
            else Size(height, width)
    }

    private fun videoMetadata(retriever: MediaMetadataRetriever): Metadata {
        val size = videoSize(retriever)
        val takenAt = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)?.let {
            try {
                // the time in the header is always UTC, 1904 if it was not set
                LocalDateTime.parse(it, VIDEO_TIME).toInstant(ZoneOffset.UTC).takeIf { time -> time > Instant.EPOCH }
            } catch (e: DateTimeParseException) {
                null
            }
        }
        val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
        return Metadata(size.width, size.height, takenAt?.toEpochMilli(), null, duration)
    }

    private fun videoFrame(retriever: MediaMetadataRetriever, maxPixels: Int): Bitmap {
        val size = limit(videoSize(retriever), maxPixels)
        return checkNotNull(retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
            size.width, size.height)) { "The video has no image" }
    }

    companion object {
        private const val QUALITY = 80
        private val EXIF_TIME = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss")
        private val VIDEO_TIME = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss[.SSS]'Z'")
    }
}
