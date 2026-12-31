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
import com.github.ruediste.p2psync.photo.PhotoService.AddResult
import com.github.ruediste.p2psync.photo.PhotoSource
import com.github.ruediste.p2psync.photo.PhotoSource.UnreadablePhotoException
import io.github.ruediste.p2psync.platform.AndroidPhotoSource
import io.github.ruediste.p2psync.platform.Gallery
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant

/** Tests reading photos on Android. Uses a device of its own, not the one of the app. */
@RunWith(AndroidJUnit4::class)
class PhotoTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val source = AndroidPhotoSource(context)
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
            val item = Gallery.list(context, 10).first { it.name.startsWith("p2psync-test") }
            Device().use { device ->
                device.photoContents.setSource(source)
                device.start(database.path, "test")
                val alice = device.createProfile("Alice")
                assertEquals(listOf(AddResult.ADDED), device.photos.add(alice, listOf(Gallery.file(context, item))))
                val entry = device.photos.get(alice, device.photos.timeline(alice).single().original())
                assertEquals(Instant.parse("2026-05-01T10:00:00Z").toEpochMilli(), entry.takenAt())
                val full = device.photoContents.fullFile(entry.fullHash())
                assertArrayEquals(photo, full.read(0, photo.size))
            }
        } finally {
            context.contentResolver.delete(uri, null, null)
        }
    }
}
