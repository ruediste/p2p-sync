package io.github.ruediste.p2psync.photo

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.ruediste.p2psync.ui.P2pSyncTheme
import io.github.ruediste.p2psync.platform.BitmapPhoto
import com.github.ruediste.p2psync.photo.PhotoReducer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Reduces photos with different formats and parameters, and compares the results with the originals. Only part of debug
 * builds. Can also be controlled by adb, see spikes/photo-reduction/README.md.
 */
class PhotoTestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null)
            startFromCommand(intent)
        setContent { P2pSyncTheme { Surface(Modifier.fillMaxSize()) { PhotoTestPage() } } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        startFromCommand(intent)
    }

    /** The extra "formats" is a list separated by commas. */
    private fun startFromCommand(intent: Intent) {
        val formats = intent.getStringExtra("formats")?.split(",")?.filter { it in photoCodecs }
        if (formats.isNullOrEmpty())
            return
        PhotoTestService.start(
            this, PhotoTestOptions(
                formats, intent.getFloatExtra("target", 85f).toDouble(), intent.getIntExtra("tiles", 16),
                intent.getIntExtra("threads", PhotoReducer.Parameters.defaultThreads())
            )
        )
    }
}

private data class Comparison(val photo: File, val result: File)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PhotoTestPage() {
    val context = LocalContext.current
    val progress by PhotoTest.progress.collectAsStateWithLifecycle()
    var codecs by rememberSaveable { mutableStateOf(listOf(photoCodecs.keys.first())) }
    var target by rememberSaveable { mutableStateOf("85") }
    var tiles by rememberSaveable { mutableStateOf("16") }
    var copied by remember { mutableStateOf(0) }
    var picked by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var comparison by remember { mutableStateOf<Comparison?>(null) }
    val picker = rememberLauncherForActivityResult(PickMultipleVisualMedia()) { picked = it }

    LaunchedEffect(picked) {
        withContext(Dispatchers.IO) { picked.forEach { copy(context, it) } }
        copied += picked.size
    }
    val comparisons by produceState(emptyList<Comparison>(), progress, copied) {
        value = withContext(Dispatchers.IO) {
            PhotoTest.photos(context).listFiles().orEmpty().sortedBy { it.name }.flatMap { photo ->
                photoCodecs.keys.map { Comparison(photo, PhotoTest.resultOf(context, photo, it)) }.filter { it.result.exists() }
            }
        }
    }
    val photoCount by produceState(0, copied, progress) {
        value = withContext(Dispatchers.IO) { PhotoTest.photos(context).listFiles().orEmpty().size }
    }

    comparison?.let {
        BackHandler { comparison = null }
        CompareView(it)
        return
    }
    val running = progress?.photo != null
    LazyColumn(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Text("Photo test", style = MaterialTheme.typography.headlineSmall)
            Text("$photoCount photos in ${PhotoTest.photos(context)}", style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                photoCodecs.keys.forEach { name ->
                    FilterChip(name in codecs, { codecs = if (name in codecs) codecs - name else codecs + name }, { Text(name) })
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val number = KeyboardOptions(keyboardType = KeyboardType.Number)
                OutlinedTextField(target, { target = it }, Modifier.weight(1f), label = { Text("Score") }, keyboardOptions = number)
                OutlinedTextField(tiles, { tiles = it }, Modifier.weight(1f), label = { Text("Tiles") }, keyboardOptions = number)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) }) { Text("Add photos") }
                if (running)
                    Button({ PhotoTest.stopped = true }) { Text("Stop") }
                else {
                    val options = target.toDoubleOrNull()?.let { score ->
                        tiles.toIntOrNull()?.takeIf { it >= 4 }
                            ?.let { PhotoTestOptions(codecs, score, it, PhotoReducer.Parameters.defaultThreads()) }
                    }
                    Button({ PhotoTestService.start(context, options!!) }, enabled = options != null && codecs.isNotEmpty() && photoCount > 0) {
                        Text("Start")
                    }
                }
            }
            progress?.let { Text("${it.done} of ${it.total}" + (it.photo?.let { photo -> ": $photo" } ?: ", written to ${it.csv.name}")) }
        }
        items(comparisons) {
            Column(Modifier.fillMaxWidth().clickable { comparison = it }.padding(vertical = 8.dp)) {
                Text(it.result.name)
                Text(
                    "${it.photo.length() / 1024} KB, reduced to ${it.result.length() / 1024} KB",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

private fun copy(context: android.content.Context, uri: Uri) {
    val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    } ?: "${uri.lastPathSegment}.jpg"
    context.contentResolver.openInputStream(uri)?.use { input ->
        File(PhotoTest.photos(context), File(name).name).outputStream().use { input.copyTo(it) }
    }
}

/** Tapping switches between the original and the result, at the same position. Not rotated according to EXIF. */
@Composable
private fun CompareView(comparison: Comparison) {
    var original by remember { mutableStateOf(true) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    // the scale is in pixels of the screen per pixel of the photo, 0 to show the whole photo
    var scale by remember { mutableFloatStateOf(0f) }
    var center by remember { mutableStateOf(Offset.Unspecified) }
    val images by produceState<Result<List<Bitmap>>?>(null, comparison) {
        value = withContext(Dispatchers.IO) {
            runCatching { listOf(comparison.photo, comparison.result).map { BitmapPhoto.decode(it.readBytes()).bitmap } }
        }
    }
    val bitmaps = images?.getOrNull()
    Box(
        Modifier.fillMaxSize().background(Color.Black).onSizeChanged { size = it }
            .pointerInput(Unit) { detectTapGestures { original = !original } }
            .pointerInput(bitmaps) {
                detectTransformGestures { _, pan, zoom, _ ->
                    val bitmap = bitmaps?.get(0) ?: return@detectTransformGestures
                    val fit = min(size.width.toFloat() / bitmap.width, size.height.toFloat() / bitmap.height)
                    val current = if (scale == 0f) fit else scale
                    val position = if (center == Offset.Unspecified) Offset(bitmap.width / 2f, bitmap.height / 2f) else center
                    scale = (current * zoom).coerceIn(fit, max(fit, MAX_SCALE))
                    center = Offset(
                        (position.x - pan.x / current).coerceIn(0f, bitmap.width.toFloat()),
                        (position.y - pan.y / current).coerceIn(0f, bitmap.height.toFloat())
                    )
                }
            }
    ) {
        if (bitmaps != null && size != IntSize.Zero)
            androidx.compose.foundation.Image(
                visiblePart(bitmaps[if (original) 0 else 1], size, scale, center).asImageBitmap(), null, Modifier.fillMaxSize()
            )
        val shownScale = if (scale == 0f) "whole photo" else "${(scale * 100).roundToInt()}%"
        Text(
            images?.exceptionOrNull()?.toString() ?: if (bitmaps == null) "Loading" else (if (original) "Original" else "Reduced") + ", $shownScale",
            Modifier.align(Alignment.BottomCenter).safeDrawingPadding().background(Color.Black.copy(alpha = .6f)).padding(8.dp),
            color = Color.White
        )
    }
}

private const val MAX_SCALE = 8f

/** Large bitmaps cannot be drawn on the screen directly. */
private fun visiblePart(bitmap: Bitmap, size: IntSize, scale: Float, center: Offset): Bitmap {
    val used = if (scale == 0f) min(size.width.toFloat() / bitmap.width, size.height.toFloat() / bitmap.height) else scale
    val x = if (center == Offset.Unspecified) bitmap.width / 2f else center.x
    val y = if (center == Offset.Unspecified) bitmap.height / 2f else center.y
    val result = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
    val left = size.width / 2f - x * used
    val top = size.height / 2f - y * used
    Canvas(result).drawBitmap(
        bitmap, null, Rect(left.roundToInt(), top.roundToInt(), (left + bitmap.width * used).roundToInt(), (top + bitmap.height * used).roundToInt()),
        Paint(Paint.FILTER_BITMAP_FLAG)
    )
    return result
}
