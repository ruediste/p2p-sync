package io.github.ruediste.p2psync.photo

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.util.Log
import com.github.ruediste.p2psync.photo.JpegMetadata
import com.github.ruediste.p2psync.photo.PhotoCodec
import com.github.ruediste.p2psync.photo.PhotoImage
import com.github.ruediste.p2psync.photo.PhotoTile
import com.github.ruediste.p2psync.photo.PixelImage
import java.io.ByteArrayOutputStream
import java.io.IOException

/** The pixels are outside of the memory of the virtual machine. */
class BitmapPhoto(val bitmap: Bitmap) : PhotoImage {
    override fun width() = bitmap.width
    override fun height() = bitmap.height

    /** Android converts the colors to sRGB. */
    override fun read(tile: PhotoTile): PixelImage {
        val pixels = IntArray(tile.width() * tile.height())
        bitmap.getPixels(pixels, 0, tile.width(), tile.x(), tile.y(), tile.width(), tile.height())
        return PixelImage(tile.width(), tile.height(), pixels)
    }

    override fun close() = bitmap.recycle()

    companion object {
        /** The orientation is ignored, as it is part of the metadata. */
        fun decode(data: ByteArray, colorSpace: ColorSpace? = null): BitmapPhoto {
            val options = BitmapFactory.Options()
            options.inPreferredConfig = Bitmap.Config.ARGB_8888
            val bitmap = BitmapFactory.decodeByteArray(data, 0, data.size, options)
                ?: throw IOException("The photo cannot be decoded")
            // the results do not contain a color profile while searching the quality
            if (colorSpace != null && bitmap.colorSpace != colorSpace)
                bitmap.setColorSpace(colorSpace)
            return BitmapPhoto(bitmap)
        }
    }
}

abstract class BitmapCodec(private val name: String, private val qualities: IntRange, private val typical: Int) : PhotoCodec {
    override fun name() = name
    override fun lowestQuality() = qualities.first
    override fun highestQuality() = qualities.last
    override fun typicalQuality() = typical

    override fun decode(data: ByteArray, source: PhotoImage): PhotoImage =
        BitmapPhoto.decode(data, (source as BitmapPhoto).bitmap.colorSpace)

    override fun create(image: PixelImage): PhotoImage =
        BitmapPhoto(Bitmap.createBitmap(image.pixels(), image.width(), image.height(), Bitmap.Config.ARGB_8888))
}

/** The encoders of Android. The metadata is only added to JPEG. */
class AndroidCodec(private val format: Bitmap.CompressFormat, name: String, qualities: IntRange, typical: Int) :
    BitmapCodec(name, qualities, typical) {
    override fun supports(width: Int, height: Int) = format == Bitmap.CompressFormat.JPEG || maxOf(width, height) <= MAX_WEBP_SIZE

    override fun encode(image: PhotoImage, quality: Int, metadata: JpegMetadata?): ByteArray {
        val out = ByteArrayOutputStream()
        if (!(image as BitmapPhoto).bitmap.compress(format, quality, out))
            throw IOException("The photo cannot be encoded by ${name()}")
        val data = out.toByteArray()
        return if (metadata != null && format == Bitmap.CompressFormat.JPEG) metadata.addTo(data) else data
    }

    private companion object {
        const val MAX_WEBP_SIZE = 16383
    }
}

/** The library built by spikes/photo-reduction/native/build_encoders.sh, which is optional. */
object PhotoEncoders {
    val available = try {
        System.loadLibrary("photoencoders")
        true
    } catch (e: UnsatisfiedLinkError) {
        Log.i("PhotoTest", "The app was built without the native encoders: ${e.message}")
        false
    }

    external fun jpeg(bitmap: Bitmap, quality: Int, fullColor: Boolean, mozjpeg: Boolean): ByteArray?

    external fun avif(
        bitmap: Bitmap, quality: Int, fullColor: Boolean, speed: Int, threads: Int,
        exif: ByteArray?, xmp: ByteArray?, colorProfile: ByteArray?
    ): ByteArray?

    external fun decodeAvif(data: ByteArray, bitmap: Bitmap): Boolean
}

class NativeJpegCodec(private val mozjpeg: Boolean, private val fullColor: Boolean) :
    BitmapCodec((if (mozjpeg) "mozjpeg" else "jpegli") + if (fullColor) "444" else "420", 50..98, 91) {
    override fun encode(image: PhotoImage, quality: Int, metadata: JpegMetadata?): ByteArray {
        val data = PhotoEncoders.jpeg((image as BitmapPhoto).bitmap, quality, fullColor, mozjpeg)
            ?: throw IOException("The photo cannot be encoded by ${name()}")
        return metadata?.addTo(data) ?: data
    }
}

/** Android guarantees to decode 4:2:0 only. The software decoder of Android 14 also accepts 4:4:4. */
open class AvifCodec(private val fullColor: Boolean, name: String = if (fullColor) "avif444" else "avif420") :
    BitmapCodec(name, 40..98, 82) {
    /** Larger images are divided into cells, which requires an even size for 4:2:0. */
    override fun supports(width: Int, height: Int) = fullColor || width % 2 == 0 && height % 2 == 0

    override fun encode(image: PhotoImage, quality: Int, metadata: JpegMetadata?): ByteArray =
        PhotoEncoders.avif(
            (image as BitmapPhoto).bitmap, quality, fullColor, SPEED, Runtime.getRuntime().availableProcessors(),
            metadata?.exif(), metadata?.xmp(), metadata?.colorProfile()
        ) ?: throw IOException("The photo cannot be encoded by ${name()}")

    private companion object {
        const val SPEED = 6
    }
}

/**
 * Calculates the score using the decoder of the library, as on the computer. The one of Android rounds the colors less
 * precisely, which is not visible, but reduces the score close to the target.
 */
class AvifLibraryCodec : AvifCodec(false, "avif420lib") {
    override fun decode(data: ByteArray, source: PhotoImage): PhotoImage {
        val original = (source as BitmapPhoto).bitmap
        val bitmap = Bitmap.createBitmap(original.width, original.height, Bitmap.Config.ARGB_8888, false, original.colorSpace!!)
        if (!PhotoEncoders.decodeAvif(data, bitmap)) {
            bitmap.recycle()
            throw IOException("The AVIF file cannot be decoded")
        }
        return BitmapPhoto(bitmap)
    }
}

/** The codecs which can be chosen, by name. */
val photoCodecs: Map<String, PhotoCodec> = (listOf(
    AndroidCodec(Bitmap.CompressFormat.JPEG, "jpeg420", 50..98, 90),
    AndroidCodec(Bitmap.CompressFormat.WEBP_LOSSY, "webp", 40..100, 94),
) + if (PhotoEncoders.available) listOf(
    NativeJpegCodec(true, false), NativeJpegCodec(true, true), NativeJpegCodec(false, false), NativeJpegCodec(false, true),
    AvifCodec(false), AvifLibraryCodec(), AvifCodec(true)
) else emptyList())
    .associateBy { it.name() }
