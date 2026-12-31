package io.github.ruediste.p2psync.platform

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Movie
import android.media.ExifInterface
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Metadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.Mp4LocationData
import androidx.media3.container.Mp4TimestampData
import androidx.media3.transformer.Composition
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.InAppMp4Muxer
import androidx.media3.transformer.Transformer
import com.github.ruediste.p2psync.photo.PhotoData
import com.github.ruediste.p2psync.photo.PhotoFormat
import com.github.ruediste.p2psync.photo.PhotoSource.Conversion
import com.github.ruediste.p2psync.photo.PhotoSource.UnreadablePhotoException
import io.github.ruediste.p2psync.P2pSyncApp
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import kotlin.math.max

/**
 * Converts files of other formats to one of the supported ones, see `doc/photos.md`. The result
 * is written to a temporary file first, as the functions of Android cannot write to the database.
 */
@OptIn(UnstableApi::class)
internal class PhotoConverter(private val context: Context, private val source: AndroidPhotoSource) {
    private class Header(val size: Size, val mediaType: String, val animated: Boolean)

    fun convert(data: PhotoData, mayCompress: Boolean, target: OutputStream): Conversion {
        val start = data.read(0, 64 * 1024)
        val result = File.createTempFile("convert", null, context.cacheDir)
        try {
            val header = header(data)
            val conversion = when {
                header == null -> convertVideo(data, mayCompress, result)
                // only the first image would remain
                isAnimatedPng(start) || isImageSequence(start) -> Conversion.UNSUPPORTED
                header.mediaType == DNG -> developRaw(data, header, result)
                !header.animated -> convertPhoto(data, result)
                header.mediaType == "image/gif" -> convertGif(data, result)
                // Android has no function to read the single images
                else -> Conversion.UNSUPPORTED
            }
            if (conversion == Conversion.DONE)
                result.inputStream().use { it.copyTo(target, COPY_BYTES) }
            return conversion
        } catch (e: IOException) {
            throw e
        } catch (e: UnreadablePhotoException) {
            throw e
        } catch (e: Exception) {
            // the decoders throw various exceptions for damaged files
            throw UnreadablePhotoException(e.toString(), e)
        } catch (e: OutOfMemoryError) {
            throw UnreadablePhotoException("The image is too large", e)
        } finally {
            result.delete()
        }
    }

    // ------------------------------------------------------------------
    // Photos
    // ------------------------------------------------------------------

    private fun <T> withImageSource(data: PhotoData, block: (ImageDecoder.Source) -> T): T =
        source.withDescriptor(data) { descriptor ->
            block(ImageDecoder.createSource {
                AssetFileDescriptor(descriptor.dup(), 0, AssetFileDescriptor.UNKNOWN_LENGTH)
            })
        }

    /** `null` if it is not an image. */
    private fun header(data: PhotoData): Header? = try {
        withImageSource(data) { image ->
            var header: Header? = null
            ImageDecoder.decodeBitmap(image) { decoder, info, _ ->
                header = Header(info.size, info.mimeType, info.isAnimated)
                decoder.setTargetSize(1, 1)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }.recycle()
            header
        }
    } catch (e: IOException) {
        null
    }

    /** With the orientation applied, and all pixels. */
    private fun decode(data: PhotoData): Bitmap = withImageSource(data) { image ->
        ImageDecoder.decodeBitmap(image) { decoder, _, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        }
    }

    private fun write(bitmap: Bitmap, format: Bitmap.CompressFormat, quality: Int, target: File) {
        try {
            target.outputStream().use {
                check(bitmap.compress(format, quality, it)) { "The photo could not be encoded" }
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun convertPhoto(data: PhotoData, target: File): Conversion {
        write(decode(data), Bitmap.CompressFormat.PNG, 100, target)
        copyMetadata(data, target)
        return Conversion.DONE
    }

    private fun developRaw(data: PhotoData, header: Header, target: File): Conversion {
        val exif = source.withDescriptor(data) { ExifInterface(it.fileDescriptor) }
        val pixels = listOf(ExifInterface.TAG_IMAGE_WIDTH, ExifInterface.TAG_IMAGE_LENGTH,
            ExifInterface.TAG_PIXEL_X_DIMENSION, ExifInterface.TAG_PIXEL_Y_DIMENSION)
            .maxOf { exif.getAttributeInt(it, 0) }
        // Android could only read the preview contained in the file, so pixels would be lost
        if (max(header.size.width, header.size.height) < pixels * MIN_RAW_PART)
            return Conversion.UNSUPPORTED
        write(decode(data), Bitmap.CompressFormat.JPEG, RAW_QUALITY, target)
        copyMetadata(data, target)
        return Conversion.DONE
    }

    /** Most of the formats do not contain any. */
    private fun copyMetadata(data: PhotoData, target: File) {
        val original = try {
            source.withDescriptor(data) { ExifInterface(it.fileDescriptor) }
        } catch (e: IOException) {
            Log.i(P2pSyncApp.TAG, "The metadata of a photo cannot be read", e)
            return
        }
        val values = METADATA.mapNotNull { tag -> original.getAttribute(tag)?.let { tag to it } }
        if (values.isEmpty())
            return
        val converted = ExifInterface(target)
        values.forEach { (tag, value) -> converted.setAttribute(tag, value) }
        converted.saveAttributes()
    }

    /** The frame control is located before the first image. */
    private fun isAnimatedPng(start: ByteArray) =
        start.size > 8 && start[0] == 0x89.toByte() && start.toString(Charsets.ISO_8859_1).substringBefore("IDAT").contains("acTL")

    private fun isImageSequence(start: ByteArray) =
        start.size > 12 && start.decodeToString(4, 12) in setOf("ftypavis", "ftyphevc", "ftyphevx", "ftypmsf1")

    // ------------------------------------------------------------------
    // Animations
    // ------------------------------------------------------------------

    /** The class is deprecated, but the only one which can draw the image of any time. */
    @Suppress("DEPRECATION")
    private fun convertGif(data: PhotoData, target: File): Conversion {
        val movie = data.open().use { Movie.decodeStream(it) } ?: return Conversion.UNSUPPORTED
        if (movie.width() <= 0 || movie.height() <= 0)
            return Conversion.UNSUPPORTED
        // small images are not supported by all encoders, and the size has to be even
        val scale = max(1, (MIN_VIDEO_PIXELS + minOf(movie.width(), movie.height()) - 1) / minOf(movie.width(), movie.height()))
        val size = Size((movie.width() * scale + 1) / 2 * 2, (movie.height() * scale + 1) / 2 * 2)
        val encoder = AnimationEncoder.create(size) ?: return Conversion.UNSUPPORTED
        val bitmap = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.scale(size.width / movie.width().toFloat(), size.height / movie.height().toFloat())
            val duration = max(movie.duration(), FRAME_MILLIS)
            encoder.encode(target, (0 until duration step FRAME_MILLIS).asSequence().map { time ->
                movie.setTime(time)
                // videos have no transparency
                canvas.drawColor(Color.WHITE)
                movie.draw(canvas, 0f, 0f)
                bitmap
            }, FRAME_MILLIS * 1000L)
        } finally {
            bitmap.recycle()
        }
        return Conversion.DONE
    }

    // ------------------------------------------------------------------
    // Videos
    // ------------------------------------------------------------------

    private fun convertVideo(data: PhotoData, mayCompress: Boolean, target: File): Conversion {
        val types = try {
            MediaExtractor().run {
                try {
                    setDataSource(PhotoDataSource(data))
                    (0 until trackCount).mapNotNull { getTrackFormat(it).getString(MediaFormat.KEY_MIME) }
                } finally {
                    release()
                }
            }
        } catch (e: IOException) {
            return Conversion.UNSUPPORTED
        }
        val video = types.firstOrNull { it.startsWith("video/") } ?: return Conversion.UNSUPPORTED
        val compress = video !in VIDEO_CODECS
        if (compress && !mayCompress)
            return Conversion.POSTPONED
        val audio = types.firstOrNull { it.startsWith("audio/") }
        // both files, and some space for other apps
        if (context.cacheDir.usableSpace < 2 * data.size() + RESERVE_BYTES)
            throw IOException("There is not enough space to convert the video")
        // the library can only read from a path
        val file = File.createTempFile("video", null, context.cacheDir)
        try {
            file.outputStream().use { out -> data.open().use { it.copyTo(out, COPY_BYTES) } }
            transform(file, target, compress, audio != null && audio !in AUDIO_CODECS, videoMetadata(data))
        } finally {
            file.delete()
        }
        return Conversion.DONE
    }

    /** The time and the location, as the library does not copy them from all formats. */
    private fun videoMetadata(data: PhotoData): List<Metadata.Entry> {
        val takenAt = source.readMetadata(PhotoFormat.MP4, data).takenAt()
        val time = if (takenAt == null) AnimationEncoder.UNKNOWN_TIME
            else Mp4TimestampData.unixTimeToMp4TimeSeconds(takenAt).let { Mp4TimestampData(it, it) }
        val location = source.withVideo(data) { it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION) }
            ?.let { LOCATION.find(it) }
            ?.let { Mp4LocationData(it.groupValues[1].toFloat(), it.groupValues[2].toFloat()) }
        return listOfNotNull(time, location)
    }

    /** Whatever does not have to be compressed is copied. */
    private fun transform(file: File, target: File, compressVideo: Boolean, compressAudio: Boolean,
        metadata: List<Metadata.Entry>) {
        val completed = CompletableFuture<Unit>()
        // it has to be used by a single thread with a message queue
        val thread = HandlerThread("video").apply { start() }
        try {
            Handler(thread.looper).post {
                try {
                    val builder = Transformer.Builder(context)
                        // unlike the one of Android, it supports VP9 and Opus
                        .setMuxerFactory(InAppMp4Muxer.Factory { entries ->
                            for (entry in metadata) {
                                entries.removeAll { it.javaClass == entry.javaClass }
                                entries.add(entry)
                            }
                        })
                        .setUsePlatformDiagnostics(false)
                        .addListener(object : Transformer.Listener {
                            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                completed.complete(Unit)
                            }

                            override fun onError(composition: Composition, exportResult: ExportResult,
                                exportException: ExportException) {
                                completed.completeExceptionally(exportException)
                            }
                        })
                    if (compressVideo)
                        builder.setVideoMimeType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    if (compressAudio)
                        builder.setAudioMimeType(MediaFormat.MIMETYPE_AUDIO_AAC)
                    builder.build().start(MediaItem.fromUri(Uri.fromFile(file)), target.path)
                } catch (e: RuntimeException) {
                    completed.completeExceptionally(e)
                }
            }
            completed.get()
        } catch (e: ExecutionException) {
            // for example, the camera is using the encoder
            if ((e.cause as? ExportException)?.errorCode in TEMPORARY_ERRORS)
                throw IOException("The video cannot be converted now: ${e.cause}", e)
            throw UnreadablePhotoException("The video cannot be converted: ${e.cause}", e)
        } finally {
            thread.quitSafely()
        }
    }

    companion object {
        private const val RESERVE_BYTES = 500_000_000L
        private val TEMPORARY_ERRORS = setOf(ExportException.ERROR_CODE_DECODER_INIT_FAILED,
            ExportException.ERROR_CODE_ENCODER_INIT_FAILED)
        /** Such as `+46.9480+007.4474/`. */
        private val LOCATION = Regex("""([+-][0-9.]+)([+-][0-9.]+)""")
        private const val DNG = "image/x-adobe-dng"
        private const val COPY_BYTES = 1024 * 1024
        private const val RAW_QUALITY = 95
        /** Some pixels at the border are not part of the photo. */
        private const val MIN_RAW_PART = 0.9
        private const val MIN_VIDEO_PIXELS = 144
        private const val FRAME_MILLIS = 40
        private val VIDEO_CODECS = setOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC,
            MediaFormat.MIMETYPE_VIDEO_VP9, MediaFormat.MIMETYPE_VIDEO_AV1)
        private val AUDIO_CODECS = setOf(MediaFormat.MIMETYPE_AUDIO_AAC, MediaFormat.MIMETYPE_AUDIO_OPUS)

        /** Without the orientation, as it has been applied. */
        private val METADATA = listOf(ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL,
            ExifInterface.TAG_DATETIME_DIGITIZED, ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
            ExifInterface.TAG_OFFSET_TIME_DIGITIZED, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
            ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF, ExifInterface.TAG_GPS_LONGITUDE,
            ExifInterface.TAG_GPS_LONGITUDE_REF, ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF,
            ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_DATESTAMP, ExifInterface.TAG_MAKE,
            ExifInterface.TAG_MODEL, ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER,
            ExifInterface.TAG_ISO_SPEED_RATINGS, ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FLASH,
            ExifInterface.TAG_IMAGE_DESCRIPTION, ExifInterface.TAG_ARTIST, ExifInterface.TAG_COPYRIGHT)
    }
}
