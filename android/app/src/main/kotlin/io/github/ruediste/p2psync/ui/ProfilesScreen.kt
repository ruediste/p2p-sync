package io.github.ruediste.p2psync.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.github.ruediste.p2psync.folder.ProfileRemoval
import com.github.ruediste.p2psync.identity.FullGuid
import com.github.ruediste.p2psync.identity.ProfileId
import com.github.ruediste.p2psync.profile.DeviceProfileConfigs
import com.github.ruediste.p2psync.profile.ProfileSyncUnit
import com.github.ruediste.p2psync.proto.Device.DeviceProfileConfigurationProto
import com.github.ruediste.p2psync.sync.OperationBasedSyncUnit
import com.github.ruediste.p2psync.sync.Participant
import com.github.ruediste.p2psync.sync.SyncStatus
import io.github.ruediste.p2psync.R
import io.github.ruediste.p2psync.modifying
import io.github.ruediste.p2psync.reading
import java.io.IOException

/** Shown until there is a profile. */
@Composable
fun SetupScreen() {
    val ui = LocalUi.current
    Scaffold(snackbarHost = { SnackbarHost(ui.snackbars) }) { padding ->
        ScrollColumn(padding) {
            Text(stringResource(R.string.welcome), style = androidx.compose.material3.MaterialTheme.typography.headlineMedium)
            Text(stringResource(R.string.welcome_text))
            AddProfile(first = true)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddProfile(first: Boolean) {
    val ui = LocalUi.current
    // explained by the welcome text
    val requestPermissions = permissionRequest()
    val added = { if (first) requestPermissions() }
    var name by rememberSaveable { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null)
            ui.run(R.string.import_failed, added) {
                val data = ui.app.contentResolver.openInputStream(uri)?.use { it.readNBytes(MAX_KEY_FILE_BYTES) }
                    ?: throw IOException(ui.text(R.string.file_unavailable))
                val profile = ui.device.importAccessKey(data)
                ui.app.settings.currentProfile = profile
            }
    }
    var scanning by rememberSaveable { mutableStateOf(false) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) scanning = true else ui.message(ui.text(R.string.scan_not_permitted))
    }
    Section(stringResource(R.string.create_profile)) {
        Muted(stringResource(R.string.create_profile_text))
        OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth().testTag("profileName"),
            label = { Text(stringResource(R.string.name)) }, singleLine = true)
        Button(enabled = name.isNotBlank(), onClick = {
            val trimmed = name.trim()
            ui.run(R.string.create_profile_failed, { name = ""; added() }) {
                ui.app.settings.currentProfile = ui.device.createProfile(trimmed)
            }
        }) { Text(stringResource(R.string.create_profile)) }
    }
    Section(stringResource(R.string.import_profile)) {
        Muted(stringResource(R.string.import_profile_text))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (ui.app.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY))
                Button(onClick = { camera.launch(Manifest.permission.CAMERA) }) { Text(stringResource(R.string.scan_code)) }
            OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text(stringResource(R.string.import_key)) }
        }
    }
    if (scanning)
        ScanProfileDialog({ scanning = false }) { exported ->
            scanning = false
            ui.run(R.string.import_failed, { ui.message(ui.text(R.string.profile_imported)); added() }) {
                ui.app.settings.currentProfile = ui.device.importAccessKey(exported)
            }
        }
}

private const val MAX_KEY_FILE_BYTES = 1024 * 1024

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProfilesScreen(padding: PaddingValues) {
    val ui = LocalUi.current
    val profiles by deviceValue(initial = emptyList<DeviceProfileConfigurationProto>()) { device.profileConfigurations() }
    val current by deviceValue<ProfileId?>(initial = null) { currentProfile() }
    ScrollColumn(padding) {
        for (config in profiles) {
            val id = remember(config) { DeviceProfileConfigs.profileId(config) }
            Profile(id, config, id == current)
        }
        AddProfile(first = false)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Profile(id: ProfileId, config: DeviceProfileConfigurationProto, current: Boolean) {
    val ui = LocalUi.current
    val name = displayName(ui, config)
    var dialog by rememberSaveable { mutableStateOf("") }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri: Uri? ->
        if (uri != null)
            ui.run(R.string.export_failed, { ui.message(ui.text(R.string.exported)) }) {
                (ui.app.contentResolver.openOutputStream(uri, "wt") ?: throw IOException(ui.text(R.string.file_unavailable)))
                    .use { it.write(ui.device.exportAccessKey(id)) }
            }
    }
    Section(name) {
        if (current)
            Text(stringResource(R.string.current_profile), color = MaterialTheme.colorScheme.primary)
        SelectionContainer { Muted(id.hex()) }
        if (config.removing)
            Text(stringResource(R.string.profile_removing))
        UnitStatus(ProfileSyncUnit.syncUnitId(id), R.string.unit_profile)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!current)
                Button(onClick = { ui.app.settings.currentProfile = id }) { Text(stringResource(R.string.select_profile)) }
            OutlinedButton(onClick = {
                ui.app.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText(ui.text(R.string.profile_id), id.hex()))
            }) { Text(stringResource(R.string.copy_id)) }
            OutlinedButton(onClick = { dialog = "rename" }) { Text(stringResource(R.string.rename)) }
            OutlinedButton(onClick = { dialog = "export" }) { Text(stringResource(R.string.export_key)) }
            OutlinedButton(onClick = { dialog = "remove" }) { Text(stringResource(R.string.remove)) }
        }
    }
    val close = { dialog = "" }
    when (dialog) {
        "rename" -> NameDialog(stringResource(R.string.rename), config.profileName, close) {
            ui.run(R.string.rename_failed) { ui.device.setProfileName(id, it) }
        }
        "export" -> AlertDialog(onDismissRequest = close, title = { Text(stringResource(R.string.export_key)) },
            text = { Text(stringResource(R.string.export_warning)) },
            confirmButton = {
                TextButton(onClick = { dialog = "code" }) { Text(stringResource(R.string.show_code)) }
                TextButton(onClick = {
                    close()
                    export.launch(name.replace(Regex("[^\\p{L}\\p{N}._-]+"), "_") + ".p2pkey")
                }) { Text(stringResource(R.string.save_file)) }
            },
            dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.cancel)) } })
        "code" -> AccessKeyDialog(id, name, close)
        "remove" -> RemoveProfileDialog(id, name, close)
    }
}

private class Removal(val profile: ProfileRemoval, val reachable: Boolean)

@Composable
private fun RemoveProfileDialog(id: ProfileId, name: String, onDismiss: () -> Unit) {
    val ui = LocalUi.current
    val state by deviceValue<Removal?>(id, initial = null) {
        Removal(device.folders.removal(id), (device.network()?.syncCtrl?.status(id)?.devices() ?: 0) > 0)
    }
    val removal = state ?: return
    val copies = removal.profile.copies()
    val onlyDevice = copies == ProfileRemoval.Copies.NONE
    val passOn = removal.profile.passOn()
    val mayWait = passOn && (onlyDevice || !removal.reachable)
    AlertDialog(onDismissRequest = onDismiss, title = { Text(stringResource(R.string.remove_profile_title, name)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (onlyDevice)
                    Text(stringResource(R.string.remove_profile_only), color = MaterialTheme.colorScheme.error)
                Text(stringResource(when (copies) {
                    ProfileRemoval.Copies.NONE -> R.string.remove_profile_only_help
                    ProfileRemoval.Copies.UNKNOWN -> R.string.remove_profile_unknown
                    ProfileRemoval.Copies.OTHER_DEVICES ->
                        if (removal.reachable) R.string.remove_profile_reachable else R.string.remove_profile_unreachable
                }))
                if (removal.profile.losesFiles())
                    Text(stringResource(R.string.folders_lost), color = MaterialTheme.colorScheme.error)
                if (onlyDevice && passOn)
                    Text(stringResource(R.string.remove_profile_shared))
            }
        },
        confirmButton = {
            if (passOn)
                TextButton(onClick = {
                    onDismiss()
                    ui.run(R.string.remove_failed) { ui.device.folders.startRemovingProfile(id) }
                }) { Text(stringResource(if (mayWait) R.string.wait else R.string.remove)) }
            if (!passOn || mayWait)
                TextButton(onClick = {
                    onDismiss()
                    ui.run(R.string.remove_failed) { ui.device.removeProfile(id) }
                }) { Text(stringResource(if (mayWait) R.string.remove_now else R.string.remove)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } })
}

private class UnitState(val joining: Boolean, val devices: List<Participant>, val changeable: Set<Participant>,
    val status: SyncStatus?)

/** Shows how the synchronization of a unit is going, and the devices taking part in it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UnitStatus(unitId: FullGuid, type: Int) {
    val ui = LocalUi.current
    val typeName = stringResource(type)
    val state by deviceValue<UnitState?>(unitId, initial = null, poll = true) {
        val profile = currentProfile()
        // must not be read while holding the device lock
        val status = device.network()?.syncCtrl?.status(unitId)
        device.reading {
            val unit: OperationBasedSyncUnit<*>? = device.findAnyUnit(unitId)
            val devices = if (unit == null || unit.isJoining || unit.hasLeft() || unit.isExcluded) emptyList()
                else unit.participants()
            UnitState(unit != null && unit.isJoining, devices,
                devices.filter { !it.removing() && profile != null &&
                    unit!!.canChangeParticipant(it.id(), profile) }.toSet(), status)
        }
    }
    val current = state ?: return
    if (current.joining)
        Text(stringResource(R.string.unit_joining, typeName))
    val status = current.status
    Muted(if (status == null) stringResource(R.string.not_connected)
        else if (status.devices() == 0) stringResource(R.string.no_other_device)
        else pluralStringResource(R.plurals.other_devices, status.devices(), status.devices()))
    if (status != null) {
        status.transfer()?.let {
            Muted(stringResource(R.string.receiving, it.operations(), size(ui.app, it.bytes())))
        }
        status.lastCompleted()?.let {
            Muted(stringResource(R.string.last_synchronized, dateTime(ui.app, it.toEpochMilli())))
        }
        status.lostSupplier()?.let { lost ->
            Text(stringResource(R.string.lost_supplier, lost.deviceName()))
            if (lost.otherAvailable())
                OutlinedButton(onClick = {
                    ui.run(R.string.action_failed) { ui.device.network()?.syncCtrl?.switchSupplier(unitId) }
                }) { Text(stringResource(R.string.use_other_device)) }
        }
        status.problem()?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
    var expanded by rememberSaveable { mutableStateOf(false) }
    if (current.devices.isNotEmpty())
        TextButton(onClick = { expanded = !expanded }) {
            Text(pluralStringResource(R.plurals.devices, current.devices.size, current.devices.size))
        }
    if (expanded)
        current.devices.forEach { Device(unitId, it, it in current.changeable, typeName) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Device(unitId: FullGuid, device: Participant, changeable: Boolean, typeName: String) {
    val ui = LocalUi.current
    var dialog by remember { mutableStateOf("") }
    fun change(failure: Int, action: (OperationBasedSyncUnit<*>, ProfileId) -> Unit) = ui.run(failure) {
        val profile = ui.currentProfile() ?: return@run
        ui.device.modifying {
            val unit: OperationBasedSyncUnit<*>? = ui.device.findAnyUnit(unitId)
            require(unit != null && !unit.isJoining && !unit.hasLeft()) { ui.text(R.string.unit_unavailable) }
            action(unit, profile)
        }
    }
    Text(if (device.local()) stringResource(R.string.this_device, device.name()) else device.name())
    if (!device.local() && device.acknowledgedMillis() != 0L)
        Muted(stringResource(R.string.last_confirmed, dateTime(ui.app, device.acknowledgedMillis())))
    if (device.removing())
        Muted(stringResource(R.string.device_removing))
    if (changeable)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { dialog = "rename" }) { Text(stringResource(R.string.rename)) }
            if (!device.local())
                TextButton(onClick = { dialog = "remove" }) { Text(stringResource(R.string.remove)) }
        }
    val close = { dialog = "" }
    when (dialog) {
        "rename" -> NameDialog(stringResource(R.string.rename), device.name(), close) { name ->
            change(R.string.rename_failed) { unit, profile -> unit.renameParticipant(device.id(), name, profile) }
        }
        "remove" -> ConfirmDialog(stringResource(R.string.remove_device_title, device.name()),
            stringResource(R.string.remove_device_text, typeName), stringResource(R.string.remove), close) {
            change(R.string.remove_failed) { unit, profile -> unit.removeParticipant(device.id(), profile) }
        }
    }
}
