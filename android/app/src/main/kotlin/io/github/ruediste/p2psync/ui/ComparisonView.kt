package io.github.ruediste.p2psync.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.graphics.Rect
import android.util.Log
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.github.ruediste.p2psync.photo.PhotoComparisonAppCtrl.ComparedPhoto
import com.github.ruediste.p2psync.photo.PhotoComparisonAppCtrl.Version
import com.github.ruediste.p2psync.photo.PhotoOrientation
import com.github.ruediste.p2psync.photo.PhotoPosition
import com.github.ruediste.p2psync.photo.PhotoTile
import io.github.ruediste.p2psync.P2pSyncApp
import io.github.ruediste.p2psync.R
import java.io.IOException
import java.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Two versions of a photo. The labels are those of the first and the second one. */
data class ComparedVersions(val photo: ComparedPhoto, val reduced: Version, val originalFirst: Boolean,
    val firstLabel: String, val secondLabel: String) {
    val first: Path get() = if (originalFirst) photo.file() else reduced.file()
    val second: Path get() = if (originalFirst) reduced.file() else photo.file()
}

/** A decoded part of both versions. The position is the one in the photo as it is shown. */
private class LoadedPart(val original: Path, val reduced: Path, val part: PhotoTile, val originalImage: ImageBitmap,
    val reducedImage: ImageBitmap) {
    fun belongsTo(versions: ComparedVersions) =
        original == versions.photo.file() && reduced == versions.reduced.file()
}

/**
 * Shows the same part of two versions of a photo, either side by side or in place of each other. Each pixel of the
 * photo is shown by one or several pixels of the screen, without smoothing. Only the visible part is decoded, and both
 * versions appear at the same time, so the time needed for loading does not reveal anything in a blind test.
 *
 * @param start changes when the view has to start at the part with the lowest score again, and with the first version
 */
@Composable
fun ComparisonView(versions: ComparedVersions, start: Any, zoom: Int, sideBySide: Boolean, modifier: Modifier = Modifier) {
    val photo = versions.photo
    // of one version
    var size by remember { mutableStateOf(IntSize.Zero) }
    var chosen by remember(start) { mutableStateOf(PhotoPosition.of(versions.reduced.worst(), zoom)) }
    var swapped by remember(start, sideBySide) { mutableStateOf(false) }
    var loaded by remember { mutableStateOf<LoadedPart?>(null) }
    var failed by remember(versions) { mutableStateOf(false) }

    fun position() = chosen.withZoom(zoom).within(size.width, size.height, photo.shownWidth(), photo.shownHeight())
    fun visible(margin: Boolean) =
        position().visible(size.width, size.height, photo.shownWidth(), photo.shownHeight(), margin)
    fun isReady() = loaded?.let { it.belongsTo(versions) && it.part.contains(visible(false)) } == true

    /** An error would end the app otherwise. Decoding starts while the next photo is being reduced, which needs a lot of memory. */
    fun fail(error: Throwable) {
        Log.w(P2pSyncApp.TAG, "A photo cannot be shown", error)
        failed = true
    }

    val complete = size == IntSize.Zero || isReady()
    LaunchedEffect(versions, zoom, size, complete) {
        // the photo can be moved while decoding
        while (size != IntSize.Zero && !isReady()) {
            val part = visible(true)
            val previous = loaded
            loaded = try {
                withContext(Dispatchers.IO) {
                    LoadedPart(photo.file(), versions.reduced.file(), part,
                        if (previous != null && previous.original == photo.file() && previous.part == part) previous.originalImage
                            else decodePart(photo.file(), photo, part),
                        decodePart(versions.reduced.file(), photo, part))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e)
                return@LaunchedEffect
            } catch (e: OutOfMemoryError) {
                fail(e)
                return@LaunchedEffect
            }
        }
    }

    @Composable
    fun Version(second: Boolean, modifier: Modifier) = Box(modifier.fillMaxHeight().clipToBounds().onSizeChanged { size = it }) {
        val current = loaded?.takeIf { it.belongsTo(versions) }
        if (current != null && size != IntSize.Zero) {
            val image = if ((if (second) versions.second else versions.first) == current.original) current.originalImage
                else current.reducedImage
            Canvas(Modifier.fillMaxSize()) {
                val position = position()
                drawImage(image, IntOffset.Zero, IntSize(image.width, image.height),
                    IntOffset(position.left(this@Canvas.size.width.toInt()) + current.part.x() * zoom,
                        position.top(this@Canvas.size.height.toInt()) + current.part.y() * zoom),
                    IntSize(image.width * zoom, image.height * zoom), filterQuality = FilterQuality.None)
            }
        } else
            Label(stringResource(if (failed) R.string.photo_not_shown else R.string.loading), Modifier.align(Alignment.Center))
        Label(if (second) versions.secondLabel else versions.firstLabel, Modifier.testTag("comparedVersion"))
    }

    Row(modifier.background(Color.Black).testTag("comparison")
        .pointerInput(sideBySide, start) { detectTapGestures { if (!sideBySide) swapped = !swapped } }
        .pointerInput(versions, zoom) {
            detectDragGestures { change, amount ->
                change.consume()
                // starts at the visible position, so dragging back after reaching the border has an effect at once
                chosen = position().dragged(amount.x.toDouble(), amount.y.toDouble())
            }
        }, Arrangement.spacedBy(2.dp)) {
        if (sideBySide) {
            Version(false, Modifier.weight(1f))
            Version(true, Modifier.weight(1f))
        } else
            Version(swapped, Modifier.weight(1f))
    }
}

@Composable
private fun Label(text: String, modifier: Modifier) =
    Text(text, modifier.background(Color.Black.copy(alpha = .6f)).padding(8.dp), Color.White)

/** @param part as it is shown, like the result */
private fun decodePart(file: Path, photo: ComparedPhoto, part: PhotoTile): ImageBitmap {
    val stored = PhotoOrientation.toStored(part, photo.orientation(), photo.width(), photo.height())
    val decoder = BitmapRegionDecoder.newInstance(file.toString())
    val bitmap = try {
        decoder.decodeRegion(Rect(stored.x(), stored.y(), stored.x() + stored.width(), stored.y() + stored.height()),
            BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
            })
    } catch (e: IllegalArgumentException) {
        throw IOException(e)
    } finally {
        decoder.recycle()
    } ?: throw IOException("The photo cannot be decoded")
    val matrix = orientationMatrix(photo.orientation())
    // the translation is added by Android
    return (if (matrix.isIdentity) bitmap
        else Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, false).also {
            // needs a lot of memory, which would only be released by the garbage collector
            if (it !== bitmap)
                bitmap.recycle()
        }).asImageBitmap()
}

/** As defined by Exif. */
internal fun orientationMatrix(orientation: Int) = Matrix().apply {
    val (xx, xy, yx, yy) = when (orientation) {
        2 -> listOf(-1f, 0f, 0f, 1f)
        3 -> listOf(-1f, 0f, 0f, -1f)
        4 -> listOf(1f, 0f, 0f, -1f)
        5 -> listOf(0f, 1f, 1f, 0f)
        6 -> listOf(0f, -1f, 1f, 0f)
        7 -> listOf(0f, -1f, -1f, 0f)
        8 -> listOf(0f, 1f, -1f, 0f)
        else -> listOf(1f, 0f, 0f, 1f)
    }
    setValues(floatArrayOf(xx, xy, 0f, yx, yy, 0f, 0f, 0f, 1f))
}
