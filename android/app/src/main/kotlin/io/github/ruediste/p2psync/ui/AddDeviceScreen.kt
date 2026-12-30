package io.github.ruediste.p2psync.ui

import android.content.pm.PackageManager
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import com.github.ruediste.p2psync.adddevice.AddDeviceAppCtrl
import com.github.ruediste.p2psync.adddevice.NewDeviceAppCtrl
import com.github.ruediste.p2psync.contact.ContactCode
import com.github.ruediste.p2psync.identity.ProfileId
import com.github.ruediste.p2psync.profile.AccessKeyQrCode
import com.github.ruediste.p2psync.profile.DeviceProfileConfigs
import com.github.ruediste.p2psync.util.Event
import io.github.ruediste.p2psync.R
import io.github.ruediste.p2psync.platform.WifiMonitor
import java.io.IOException
import java.util.function.Consumer

private const val MAX_KEY_FILE_BYTES = 1024 * 1024
private const val PIN_DIGITS = 6

/** The state of an application controller, which triggers the event on any thread. */
@Composable
private fun <C, T> controllerState(controller: C, changed: Event<C>, read: (C) -> T): State<T> {
    val state = remember(controller) { mutableStateOf(read(controller)) }
    DisposableEffect(controller) {
        val listener = Consumer<C> { state.value = read(controller) }
        changed.addListener(listener)
        // it could have changed in the meantime
        state.value = read(controller)
        onDispose { changed.removeListener(listener) }
    }
    return state
}

/** Active while the screen is shown. Turning the phone must not end what is going on. */
@Composable
private fun WhileShown(key: Any, isRunning: () -> Boolean, start: () -> Unit, stop: () -> Unit) {
    val activity = LocalActivity.current
    DisposableEffect(key) {
        if (!isRunning())
            start()
        onDispose { if (activity?.isChangingConfigurations != true) stop() }
    }
}

/** Without a network, the other device cannot be found. */
@Composable
private fun NetworkProblem() {
    val ui = LocalUi.current
    val requestPermissions = permissionRequest()
    val status by ui.phone.wifi.status.collectAsState()
    val text = when (status) {
        WifiMonitor.Status.AVAILABLE -> return
        WifiMonitor.Status.NOT_CONNECTED -> R.string.network_not_connected
        WifiMonitor.Status.METERED -> R.string.network_metered
        WifiMonitor.Status.NOT_PERMITTED -> R.string.network_not_permitted
    }
    Text(stringResource(text), color = MaterialTheme.colorScheme.error)
    if (status == WifiMonitor.Status.NOT_PERMITTED)
        Button(onClick = requestPermissions) { Text(stringResource(R.string.allow)) }
}

/** Adds another device to the current profile: finds it, and shows the PIN to be entered there. */
@Composable
fun AddDeviceScreen(onBack: () -> Unit) {
    val ui = LocalUi.current
    val ctrl = ui.device.addDevice
    val state by controllerState(ctrl, ctrl.changed) { it.state() }
    WhileShown(ctrl, { ctrl.state() !is AddDeviceAppCtrl.Idle }, ctrl::startSearching, ctrl::stop)
    DetailScreen(stringResource(R.string.add_device), onBack) { padding ->
        ScrollColumn(padding) {
            Section {
                NetworkProblem()
                when (val current = state) {
                    is AddDeviceAppCtrl.Idle -> {}
                    is AddDeviceAppCtrl.Searching -> {
                        Text(stringResource(R.string.add_device_help))
                        Muted(stringResource(if (current.devices().isEmpty()) R.string.add_device_searching else R.string.add_device_select))
                        for (device in current.devices())
                            OutlinedButton(onClick = {
                                ui.run(R.string.action_failed) { ui.currentProfile()?.let { ctrl.add(it, device) } }
                            }, Modifier.fillMaxWidth().testTag("waitingDevice")) { Text(device.name()) }
                    }
                    is AddDeviceAppCtrl.Connecting -> Text(stringResource(R.string.connecting))
                    is AddDeviceAppCtrl.ShowPin -> {
                        Text(stringResource(R.string.enter_pin_there, current.device().name()))
                        // the digits are otherwise read as a number
                        val digits = current.pin().toCharArray().joinToString(" ")
                        Text(current.pin().take(3) + " " + current.pin().drop(3),
                            Modifier.testTag("shownPin").semantics { contentDescription = digits },
                            style = MaterialTheme.typography.displayMedium)
                        if (current.wrongEntries() > 0)
                            WrongPin(current.wrongEntries())
                        Muted(stringResource(R.string.only_own_devices))
                        OutlinedButton(onClick = ctrl::startSearching) { Text(stringResource(R.string.cancel)) }
                    }
                    is AddDeviceAppCtrl.Added -> {
                        Text(stringResource(R.string.device_added, current.device().name()))
                        Button(onClick = onBack) { Text(stringResource(R.string.ok)) }
                    }
                    is AddDeviceAppCtrl.Failed -> {
                        Text(stringResource(R.string.device_not_added, current.device().name()))
                        Text(current.problem().text)
                        Button(onClick = ctrl::startSearching) { Text(stringResource(R.string.try_again)) }
                    }
                }
            }
            val profile by deviceValue<Pair<ProfileId, String>?>(initial = null) {
                val id = currentProfile()
                device.profileConfigurations().find { DeviceProfileConfigs.profileId(it) == id }
                    ?.let { id!! to displayName(this, it) }
            }
            profile?.let { (id, name) ->
                val export = accessKeyExport(id, name)
                Section(stringResource(R.string.other_ways)) {
                    Muted(stringResource(R.string.add_device_other_ways))
                    OutlinedButton(onClick = export) { Text(stringResource(R.string.export_key)) }
                }
            }
        }
    }
}

@Composable
private fun WrongPin(wrongEntries: Int) {
    val remaining = AddDeviceAppCtrl.MAX_ENTRIES - wrongEntries
    Text(pluralStringResource(R.plurals.wrong_pin, remaining, remaining), color = MaterialTheme.colorScheme.error)
}

/**
 * Uses the profile of another device on this phone, by entering the PIN shown there, scanning its QR
 * code, or importing a file.
 *
 * @param onAdded called after the profile has become the current one
 */
@Composable
fun UseExistingScreen(onBack: () -> Unit, onAdded: () -> Unit) {
    val ui = LocalUi.current
    val ctrl = ui.device.newDevice
    val state by controllerState(ctrl, ctrl.changed) { it.state() }
    WhileShown(ctrl, { ctrl.state() !is NewDeviceAppCtrl.Idle }, ctrl::start, ctrl::stop)
    val done = { ui.message(ui.text(R.string.profile_imported)); onAdded() }
    LaunchedEffect(state) {
        (state as? NewDeviceAppCtrl.Added)?.let {
            ui.app.settings.currentProfile = it.profile()
            done()
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null)
            ui.run(R.string.import_failed, done) {
                val data = ui.app.contentResolver.openInputStream(uri)?.use { it.readNBytes(MAX_KEY_FILE_BYTES) }
                    ?: throw IOException(ui.text(R.string.file_unavailable))
                ui.app.settings.currentProfile = ui.device.importAccessKey(data)
            }
    }
    val scan = qrCodeScanner(R.string.scan_help) { content ->
        val exported = AccessKeyQrCode.parse(content)
        if (exported.isPresent)
            ui.run(R.string.import_failed, done) {
                ui.app.settings.currentProfile = ui.device.importAccessKey(exported.get())
            }
        if (exported.isPresent) null
        else if (ContactCode.find(content).isPresent) R.string.scan_is_contact_code
        else R.string.scan_other_code
    }
    DetailScreen(stringResource(R.string.import_profile), onBack) { padding ->
        ScrollColumn(padding) {
            Section {
                NetworkProblem()
                when (val current = state) {
                    is NewDeviceAppCtrl.Idle -> {}
                    is NewDeviceAppCtrl.Waiting -> {
                        current.problem()?.let { Text(it.text, color = MaterialTheme.colorScheme.error) }
                        Text(stringResource(R.string.use_existing_help))
                    }
                    is NewDeviceAppCtrl.EnterPin -> {
                        if (current.wrongEntries() > 0)
                            WrongPin(current.wrongEntries())
                        else
                            Text(stringResource(R.string.enter_pin))
                        // empty again after a wrong entry
                        var pin by remember(current) { mutableStateOf("") }
                        OutlinedTextField(pin, { entered -> pin = entered.filter { it in '0'..'9' }.take(PIN_DIGITS) },
                            Modifier.testTag("pin"), label = { Text(stringResource(R.string.pin)) }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                        Button(onClick = { ctrl.enterPin(pin) }, enabled = pin.length == PIN_DIGITS) {
                            Text(stringResource(R.string.continue_))
                        }
                    }
                    is NewDeviceAppCtrl.Checking -> Text(stringResource(R.string.checking_pin))
                    is NewDeviceAppCtrl.Added -> Text(stringResource(R.string.profile_imported))
                    is NewDeviceAppCtrl.Failed -> {
                        Text(current.problem().text)
                        Button(onClick = ctrl::start) { Text(stringResource(R.string.try_again)) }
                    }
                }
            }
            Section(stringResource(R.string.other_ways)) {
                Muted(stringResource(R.string.import_profile_text))
                if (ui.app.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY))
                    OutlinedButton(onClick = scan) { Text(stringResource(R.string.scan_code)) }
                TextButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text(stringResource(R.string.import_key)) }
            }
        }
    }
}
