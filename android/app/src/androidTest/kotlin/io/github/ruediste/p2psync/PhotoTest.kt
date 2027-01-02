package io.github.ruediste.p2psync

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.media.ExifInterface
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.github.ruediste.p2psync.device.Device
import com.github.ruediste.p2psync.photo.PhotoData
import com.github.ruediste.p2psync.photo.PhotoFormat
import com.github.ruediste.p2psync.photo.PhotoFormats
import com.github.ruediste.p2psync.photo.PhotoQuality
import com.github.ruediste.p2psync.photo.PhotoReducer
import com.github.ruediste.p2psync.photo.PhotoService.AddResult
import com.github.ruediste.p2psync.photo.PhotoSource
import com.github.ruediste.p2psync.photo.PhotoSource.Conversion
import com.github.ruediste.p2psync.photo.PhotoSource.UnreadablePhotoException
import io.github.ruediste.p2psync.platform.AndroidPhotoSource
import io.github.ruediste.p2psync.platform.Gallery
import io.github.ruediste.p2psync.platform.PhotoEncoder
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import kotlin.random.Random

/** Tests reading photos on Android. Uses a device of its own, not the one of the app. */
@RunWith(AndroidJUnit4::class)
class PhotoTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val source = AndroidPhotoSource(context)
    private val gallery = Gallery(context)
    private val file = File(context.cacheDir, "photo-test.jpg")
    private val database = File(context.cacheDir, "photo-test.db")

    @After
    fun tearDown() {
        file.delete()
        database.delete()
    }

    /** An image with a red stripe on the left side. */
    private fun image(format: Bitmap.CompressFormat): ByteArray {
        val bitmap = Bitmap.createBitmap(1200, 600, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.BLUE)
        Canvas(bitmap).apply { clipRect(0, 0, 300, 600) }.drawColor(Color.RED)
        return ByteArrayOutputStream().also { bitmap.compress(format, 90, it) }.toByteArray()
    }

    /** A JPEG file which has to be rotated clockwise. */
    private fun rotatedPhoto(): ByteArray {
        file.writeBytes(image(Bitmap.CompressFormat.JPEG))
        ExifInterface(file.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, "6")
            setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:05:01 12:00:00")
            setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, "+02:00")
            saveAttributes()
        }
        return file.readBytes()
    }

    /**
     * Reads a rotated photo. Verifies the time, that the size is the one of the rotated image, and
     * that the stripe is at the top of the preview.
     */
    @Test
    fun orientationIsApplied() {
        val data = PhotoData.of(rotatedPhoto())
        assertEquals(PhotoSource.Metadata(600, 1200, Instant.parse("2026-05-01T10:00:00Z").toEpochMilli(), 120, 0),
            source.readMetadata(PhotoFormat.JPEG, data))
        val preview = source.createPreview(PhotoFormat.JPEG, data, 320)
        val bitmap = BitmapFactory.decodeByteArray(preview, 0, preview.size)
        assertEquals(160, bitmap.width)
        assertEquals(320, bitmap.height)
        assertTrue(Color.red(bitmap.getPixel(80, 20)) > 200)
        assertTrue(Color.blue(bitmap.getPixel(80, 300)) > 200)
    }

    /** Verifies that PNG and WebP can be read, and that damaged files cause the expected exception. */
    @Test
    fun otherFormats() {
        for ((format, compression) in listOf(PhotoFormat.PNG to Bitmap.CompressFormat.PNG,
            PhotoFormat.WEBP to Bitmap.CompressFormat.WEBP_LOSSY)) {
            val data = image(compression)
            assertEquals(format, PhotoFormats.detect(PhotoData.of(data)))
            val preview = source.createPreview(format, PhotoData.of(data), 2048)
            assertEquals(1200, BitmapFactory.decodeByteArray(preview, 0, preview.size).width)
            assertThrows(UnreadablePhotoException::class.java) {
                source.createPreview(format, PhotoData.of(data.copyOf(40)), 320)
            }
        }
    }

    /** A photo with a gradient and some noise in a high quality, which has to be rotated. */
    private fun largePhoto(): ByteArray {
        val random = Random(1)
        val pixels = IntArray(1200 * 900) {
            val noise = random.nextInt(5)
            Color.rgb(60 + it % 1200 / 10 + noise, 90 + it / 1200 / 8 + noise, 180 + noise)
        }
        file.outputStream().use {
            Bitmap.createBitmap(pixels, 1200, 900, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 100, it)
        }
        ExifInterface(file.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, "6")
            saveAttributes()
        }
        return file.readBytes()
    }

    /**
     * Reduces a photo using the encoder which is part of the app. Verifies that the result is smaller, still has the
     * orientation, and is not reduced again.
     */
    @Test
    fun photoIsReduced() {
        assertTrue(PhotoEncoder.available)
        val original = largePhoto()
        val reduced = checkNotNull(source.reduce(PhotoData.of(original), PhotoQuality.NO_VISIBLE_DIFFERENCE, PhotoReducer.Observer.NONE))
        assertTrue(reduced.size <= original.size * 0.8)
        val metadata = source.readMetadata(PhotoFormat.JPEG, PhotoData.of(reduced))
        assertEquals(900, metadata.width())
        assertEquals(1200, metadata.height())
        assertNull(source.reduce(PhotoData.of(reduced), PhotoQuality.NO_VISIBLE_DIFFERENCE, PhotoReducer.Observer.NONE))
        assertNull(source.reduce(PhotoData.of(original), PhotoQuality.BEST, PhotoReducer.Observer.NONE))
    }

    private fun convert(data: ByteArray): Pair<Conversion, ByteArray> {
        val target = ByteArrayOutputStream()
        return source.convert(PhotoData.of(data), "test", false, target) to target.toByteArray()
    }

    /** A bitmap file with 24 bits per pixel, the lower half red and the upper half blue. */
    private fun bmp(size: Int): ByteArray {
        val rowBytes = (size * 3 + 3) / 4 * 4
        val buffer = ByteBuffer.allocate(54 + rowBytes * size).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("BM".toByteArray()).putInt(buffer.capacity()).putInt(0).putInt(54)
        buffer.putInt(40).putInt(size).putInt(size).putShort(1).putShort(24).putInt(0).putInt(rowBytes * size)
        for (y in 0 until size)
            for (x in 0 until size) {
                val start = 54 + y * rowBytes + x * 3
                buffer.put(start, if (y < size / 2) 0 else -1)
                buffer.put(start + 2, if (y < size / 2) -1 else 0)
            }
        return buffer.array()
    }

    /** A GIF file with a single black or white pixel per image. */
    private fun gif(images: Int): ByteArray = ByteArrayOutputStream().apply {
        fun bytes(vararg values: Int) = values.forEach { write(it) }
        write("GIF89a".toByteArray())
        bytes(1, 0, 1, 0, 0x80, 0, 0, 0, 0, 0, 255, 255, 255)
        repeat(images) {
            bytes(0x21, 0xF9, 4, 0, 50, 0, 0, 0) // shown for half a second
            bytes(0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, if (it % 2 == 0) 0x44 else 0x4C, 1, 0)
        }
        bytes(0x3B)
    }.toByteArray()

    /** Converts photos of other formats. Verifies that the result is a PNG file with the same pixels. */
    @Test
    fun photosAreConverted() {
        val (conversion, result) = convert(bmp(64))
        assertEquals(Conversion.DONE, conversion)
        assertEquals(PhotoFormat.PNG, PhotoFormats.detect(PhotoData.of(result)))
        val bitmap = BitmapFactory.decodeByteArray(result, 0, result.size)
        assertEquals(64, bitmap.width)
        assertEquals(Color.BLUE, bitmap.getPixel(5, 5))
        assertEquals(Color.RED, bitmap.getPixel(5, 60))

        assertEquals(PhotoFormat.PNG, PhotoFormats.detect(PhotoData.of(convert(gif(1)).second)))
    }

    /** Converts an animation. Verifies that the result is a video with the same duration. */
    @Test
    fun animationIsConverted() {
        val (conversion, result) = convert(gif(4))
        assertEquals(Conversion.DONE, conversion)
        val format = PhotoFormats.detect(PhotoData.of(result))
        assertEquals(PhotoFormat.MP4, format)
        val metadata = source.readMetadata(format, PhotoData.of(result))
        // the time in the gallery is used instead
        assertNull(metadata.takenAt())
        assertTrue("${metadata.duration()}", metadata.duration() in 1800..2200)
    }

    /** Verifies that files which are neither photos nor videos are refused, without writing anything. */
    @Test
    fun otherFilesAreNotConverted() {
        val (conversion, result) = convert("This is just a text".toByteArray())
        assertEquals(Conversion.UNSUPPORTED, conversion)
        assertEquals(0, result.size)
    }

    /**
     * Adds a photo of the gallery to a library. Verifies that the full file is identical to the one
     * in the gallery, and that the time is known.
     */
    @Test
    fun photoOfGalleryIsAdded() {
        Gallery.PERMISSIONS.forEach {
            InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(context.packageName, it)
        }
        val photo = rotatedPhoto()
        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "p2psync-test.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
        })!!
        try {
            context.contentResolver.openOutputStream(uri)!!.use { it.write(photo) }
            val item = gallery.list(10).first { it.name.startsWith("p2psync-test") }
            Device().use { device ->
                device.photoContents.setSource(source)
                device.start(database.path, "test")
                val alice = device.createProfile("Alice")
                assertEquals(listOf(AddResult.ADDED), device.photos.add(alice, listOf(gallery.file(item))))
                val entry = device.photos.get(alice, device.photos.timeline(alice).single().original())
                assertEquals(Instant.parse("2026-05-01T10:00:00Z").toEpochMilli(), entry.takenAt())
                val full = device.photoContents.fullFile(entry.fullHash())
                assertArrayEquals(photo, full.read(0, photo.size))

                // the same file is found by the backup, and not added again
                val album = gallery.albums().single { it.id == item.album }
                assertTrue(album.count > 0)
                assertEquals(1, gallery.files(setOf(album.id), item.generation - 1).count { it.id() == item.id })
                assertTrue(gallery.files(setOf(album.id), gallery.generation()).isEmpty())
            }
        } finally {
            context.contentResolver.delete(uri, null, null)
        }
    }

    /**
     * Saves a photo to the gallery, and fails to save another one. Verifies that only the complete
     * file is found there, with the same content and as recently added, and that Android accepts a
     * request to delete it.
     */
    @Test
    fun photoIsSavedToGallery() {
        Gallery.PERMISSIONS.forEach {
            InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(context.packageName, it)
        }
        val photo = rotatedPhoto()
        val name = "p2psync-saved-${System.nanoTime()}.jpg"
        val start = System.currentTimeMillis() / 1000 * 1000
        assertTrue(!gallery.save("incomplete-$name", PhotoFormat.JPEG) { false })
        assertTrue(gallery.save(name, PhotoFormat.JPEG) { it.write(photo); true })
        val item = gallery.list(10).single { it.name.endsWith(name) }
        try {
            assertEquals(name, item.name)
            val file = gallery.files(setOf(item.album), item.generation - 1).single { it.id() == item.id }
            assertArrayEquals(photo, file.file().open().use { it.readBytes() })
            assertTrue(file.addedAt() >= start)
            gallery.deleteRequest(listOf(file))
        } finally {
            context.contentResolver.delete(item.uri, null, null)
        }
    }
}
