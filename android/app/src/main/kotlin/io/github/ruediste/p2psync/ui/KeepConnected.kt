package io.github.ruediste.p2psync.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.ruediste.p2psync.platform.WifiMonitor
import kotlinx.coroutines.awaitCancellation

/** Runs the network while the app is visible and in a suitable network. */
@Composable
fun KeepConnected() {
    val ui = LocalUi.current
    val owner = LocalLifecycleOwner.current
    // the permission could have been changed in the settings
    LifecycleEventEffect(Lifecycle.Event.ON_START) { ui.phone.wifi.update() }
    val status by ui.phone.wifi.status.collectAsState()
    LaunchedEffect(ui, status) {
        if (status == WifiMonitor.Status.AVAILABLE)
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                ui.phone.network.request(VISIBLE)
                try {
                    awaitCancellation()
                } finally {
                    ui.phone.network.release(VISIBLE)
                }
            }
    }
}

private const val VISIBLE = "visible"

/** Like [deviceValue], for values which can be read even if the device is blocked. */
@Composable
fun <T> deviceValueUnchecked(block: Ui.() -> T): State<T> {
    val ui = LocalUi.current
    return produceState(ui.block(), ui) { ui.phone.version.collect { value = ui.block() } }
}

/** Asks for the permissions the user has not decided about yet. */
@Composable
fun permissionRequest(onResult: () -> Unit = {}): () -> Unit {
    val ui = LocalUi.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        ui.phone.wifi.update()
        onResult()
    }
    return {
        launcher.launch(listOfNotNull(WifiMonitor.PERMISSION, Manifest.permission.POST_NOTIFICATIONS).toTypedArray())
    }
}
