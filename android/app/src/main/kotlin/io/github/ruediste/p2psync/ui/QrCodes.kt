package io.github.ruediste.p2psync.ui

import android.Manifest
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.github.ruediste.p2psync.identity.ProfileId
import com.github.ruediste.p2psync.profile.AccessKeyQrCode
import com.github.ruediste.p2psync.util.QrCodes
import io.github.ruediste.p2psync.P2pSyncApp
import io.github.ruediste.p2psync.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import kotlin.math.floor

/**
 * Shows the access key of a profile as QR code. It does not appear in screenshots and in the list of the
 * recent apps, and is closed when the app is not visible anymore.
 */
@Composable
fun AccessKeyDialog(profile: ProfileId, name: String, onDismiss: () -> Unit) {
    val ui = LocalUi.current
    var code by remember { mutableStateOf<Array<BooleanArray>?>(null) }
    LaunchedEffect(profile) {
        try {
            code = withContext(Dispatchers.IO) { AccessKeyQrCode.create(ui.device.exportAccessKey(profile)) }
        } catch (e: RuntimeException) {
            ui.message(ui.text(R.string.show_code_failed) + ": " + e.message)
            onDismiss()
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { onDismiss() }
    val shown = code ?: return
    AlertDialog(onDismissRequest = onDismiss, title = { Text(name) },
        text = {
            Column {
                QrCode(shown, stringResource(R.string.show_code), Modifier.fillMaxWidth())
                Muted(stringResource(R.string.show_code_help), Modifier.padding(top = 12.dp))
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ok)) } },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn))
}

/** Always black on white, as not all apps can scan inverted codes. */
@Composable
fun QrCode(code: Array<BooleanArray>, description: String, modifier: Modifier) {
    Canvas(modifier.aspectRatio(1f).background(Color.White).testTag("qrCode")
        .semantics { contentDescription = description }) {
        // whole pixels, so all modules have the same size
        val scale = floor(size.minDimension / code.size).coerceAtLeast(1f)
        val offset = floor((size.minDimension - scale * code.size) / 2)
        code.forEachIndexed { y, row ->
            row.forEachIndexed { x, dark ->
                if (dark)
                    drawRect(Color.Black, Offset(offset + x * scale, offset + y * scale), Size(scale, scale))
            }
        }
    }
}

/**
 * Asks for the permission to use the camera, and opens the [ScanDialog].
 *
 * @return starts scanning
 */
@Composable
fun qrCodeScanner(@StringRes help: Int, onContent: (String) -> Int?): () -> Unit {
    val ui = LocalUi.current
    var scanning by rememberSaveable { mutableStateOf(false) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) scanning = true else ui.message(ui.text(R.string.scan_not_permitted))
    }
    if (scanning)
        ScanDialog(help, { scanning = false }) { content -> onContent(content).also { if (it == null) scanning = false } }
    return { camera.launch(Manifest.permission.CAMERA) }
}

/** Searches the code in the images of the camera. Calls [onContent] on a background thread. */
class QrCodeAnalyzer(private val onContent: (String) -> Unit) : ImageAnalysis.Analyzer {
    override fun analyze(image: ImageProxy) = image.use {
        // the first plane contains the brightness
        val plane = it.planes[0]
        val data = ByteArray(plane.buffer.remaining())
        plane.buffer.get(data)
        // the last row can be shorter than the others
        val complete = data.copyOf(plane.rowStride * it.height)
        QrCodes.scan(complete, plane.rowStride, it.width, it.height).ifPresent(onContent)
    }
}

/**
 * Scans a QR code with the camera. The permission has to be granted already.
 *
 * @param help      what to scan
 * @param onContent called for each code. Returns why it is not the expected one, or `null` if it was accepted
 */
@Composable
fun ScanDialog(@StringRes help: Int, onDismiss: () -> Unit, onContent: (String) -> Int?) {
    var refused by remember { mutableStateOf<Int?>(null) }
    var failed by remember { mutableStateOf(false) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box {
                Camera({ refused = onContent(it) }, { failed = true })
                Surface(Modifier.align(Alignment.TopCenter).fillMaxWidth(), color = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f)) {
                    Text(stringResource(if (failed) R.string.scan_failed else refused ?: help), Modifier.padding(16.dp))
                }
                Button(onClick = onDismiss, Modifier.align(Alignment.BottomCenter).padding(32.dp)) {
                    Text(stringResource(R.string.cancel))
                }
            }
        }
    }
}

@Composable
private fun Camera(onContent: (String) -> Unit, onFailure: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val currentOnContent by rememberUpdatedState(onContent)
    val controller = remember { LifecycleCameraController(context) }
    DisposableEffect(owner) {
        val executor = Executors.newSingleThreadExecutor()
        var last: String? = null
        var closed = false
        controller.imageAnalysisResolutionSelector = ResolutionSelector.Builder().setResolutionStrategy(
            ResolutionStrategy(android.util.Size(1280, 960), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)).build()
        controller.setImageAnalysisAnalyzer(executor, QrCodeAnalyzer { content ->
            // the same code is found in many images
            if (content != last) {
                last = content
                context.mainExecutor.execute { currentOnContent(content) }
            }
        })
        controller.setEnabledUseCases(CameraController.IMAGE_ANALYSIS)
        controller.initializationFuture.addListener({
            if (closed) // before the camera was ready
                return@addListener
            try {
                if (!controller.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA))
                    controller.cameraSelector = CameraSelector.DEFAULT_FRONT_CAMERA
                controller.bindToLifecycle(owner)
            } catch (e: RuntimeException) {
                Log.w(P2pSyncApp.TAG, "The camera could not be started", e)
                onFailure()
            }
        }, context.mainExecutor)
        onDispose {
            closed = true
            controller.unbind()
            executor.shutdown()
        }
    }
    AndroidView({ PreviewView(it).apply { this.controller = controller } }, Modifier.fillMaxSize())
}
