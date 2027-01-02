package io.github.ruediste.p2psync.platform

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.util.Log
import com.github.ruediste.p2psync.photo.JpegMetadata
import com.github.ruediste.p2psync.photo.JpegReduction
import com.github.ruediste.p2psync.photo.PhotoCodec
import com.github.ruediste.p2psync.photo.PhotoImage
import com.github.ruediste.p2psync.photo.PhotoTile
import com.github.ruediste.p2psync.photo.PixelImage
import io.github.ruediste.p2psync.P2pSyncApp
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

/** The library built from the directory `native`. */
object PhotoEncoder {
    /** Only phones and emulators with 64 bits are supported. */
    val available = try {
        System.loadLibrary("photojpeg")
        true
    } catch (e: UnsatisfiedLinkError) {
        Log.w(P2pSyncApp.TAG, "Photos are not reduced, as the encoder cannot be loaded", e)
        false
    }

    /** `null` if the bitmap cannot be encoded. */
    external fun encode(bitmap: Bitmap, quality: Int): ByteArray?
}

/** JPEG by mozjpeg, with half of the resolution for colors (4:2:0). */
class MozJpegCodec : BitmapCodec("mozjpeg420", 50..98, 91) {
    override fun encode(image: PhotoImage, quality: Int, metadata: JpegMetadata?): ByteArray {
        val data = PhotoEncoder.encode((image as BitmapPhoto).bitmap, quality)
            ?: throw IOException("The photo cannot be encoded")
        return metadata?.addTo(data) ?: data
    }
}

/** Reduces photos on the phone. */
class PhotoReductionPlatform(private val context: Context) : JpegReduction.Platform {
    /**
     * The original and the result are in the memory at the same time, with 4 bytes per pixel. Android stops apps
     * without notice if there is not enough, so a photo which could cause that remains as it is.
     */
    override fun maxPixels(isDecoded: Boolean): Long {
        val memory = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
        val available = memory.availMem - memory.threshold - RESERVE
        return if (memory.lowMemory) 0 else
            (available / if (isDecoded) BYTES_PER_PIXEL - ORIGINAL_BYTES_PER_PIXEL else BYTES_PER_PIXEL).coerceIn(0, MAX_PIXELS)
    }

    override fun decode(jpeg: ByteArray): PhotoImage = BitmapPhoto.decode(jpeg)

    override fun codec(): PhotoCodec = MozJpegCodec()

    private companion object {
        const val MAX_PIXELS = 51_000_000L
        const val ORIGINAL_BYTES_PER_PIXEL = 4
        /** The original, 8 for either the encoder or the result, and 3 to show a part of the result meanwhile. */
        const val BYTES_PER_PIXEL = 15
        /** The available memory changes while a photo is being reduced. */
        const val RESERVE = 150_000_000L
    }
}
