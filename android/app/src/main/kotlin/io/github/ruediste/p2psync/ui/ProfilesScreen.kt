package io.github.ruediste.p2psync.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.activity.compose.BackHandler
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
import androidx.compose.runtime.produceState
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
import com.github.ruediste.p2psync.identity.ParticipantId
import com.github.ruediste.p2psync.identity.ProfileId
import com.github.ruediste.p2psync.profile.DeviceProfileConfigs
import com.github.ruediste.p2psync.profile.ProfileSyncUnit
import com.github.ruediste.p2psync.proto.Device.DeviceProfileConfigurationProto
import com.github.ruediste.p2psync.sync.OperationBasedSyncUnit
import com.github.ruediste.p2psync.status.OtherDevices
import com.github.ruediste.p2psync.status.RequiredUpdate
import com.github.ruediste.p2psync.sync.Participant
import com.github.ruediste.p2psync.sync.SyncStatus
import io.github.ruediste.p2psync.R
import io.github.ruediste.p2psync.modifying
import io.github.ruediste.p2psync.reading
import java.io.IOException
import java.time.Instant
import java.util.Optional
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Shown until there is a profile. */
@Composable
fun SetupScreen() {
    val ui = LocalUi.current
    // explained by the welcome text
    val requestPermissions = permissionRequest()
    var useExisting by rememberSaveable { mutableStateOf(false) }
    if (useExisting) {
        BackHandler { useExisting = false }
        UseExistingScreen({ useExisting = false }, {})
        return
    }
    Scaffold(snackbarHost = { SnackbarHost(ui.snackbars) }) { padding ->
        ScrollColumn(padding) {
            Text(stringResource(R.string.welcome), style = MaterialTheme.typography.headlineMedium)
            Text(stringResource(R.string.welcome_text))
            AddProfile(requestPermissions) {
                // the other device cannot be found otherwise
                requestPermissions()
                useExisting = true
            }
        }
    }
}

@Composable
private fun AddProfile(onCreated: () -> Unit, onUseExisting: () -> Unit) {
    val ui = LocalUi.current
    var name by rememberSaveable { mutableStateOf("") }
    Section(stringResource(R.string.new_profile)) {
        Muted(stringResource(R.string.create_profile_text))
        OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth().testTag("profileName"),
            label = { Text(stringResource(R.string.your_name)) }, singleLine = true)
        Button(enabled = name.isNotBlank(), onClick = {
            val trimmed = name.trim()
            ui.run(R.string.create_profile_failed, { name = ""; onCreated() }) {
                ui.app.settings.currentProfile = ui.device.createProfile(trimmed)
            }
        }) { Text(stringResource(R.string.create_profile)) }
    }
    Section(stringResource(R.string.import_profile)) {
        Muted(stringResource(R.string.use_existing_text))
        OutlinedButton(onClick = onUseExisting) { Text(stringResource(R.string.import_profile)) }
    }
}

/** The technical details of the profiles, and further profiles. */
@Composable
fun ProfilesScreen(padding: PaddingValues, onAddDevice: () -> Unit, onUseExisting: () -> Unit) {
    val profiles by deviceValue(initial = emptyList<DeviceProfileConfigurationProto>()) { device.profileConfigurations() }
    val current by deviceValue<ProfileId?>(initial = null) { currentProfile() }
    ScrollColumn(padding) {
        OtherConnections()
        for (config in profiles) {
            val id = remember(config) { DeviceProfileConfigs.profileId(config) }
            Profile(id, config, id == current, onAddDevice)
        }
        Text(stringResource(R.string.other_profiles), style = MaterialTheme.typography.titleMedium)
        Muted(stringResource(R.string.other_profiles_text))
        AddProfile({}, onUseExisting)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Profile(id: ProfileId, config: DeviceProfileConfigurationProto, current: Boolean, onAddDevice: () -> Unit) {
    val ui = LocalUi.current
    val name = displayName(ui, config)
    var dialog by rememberSaveable { mutableStateOf("") }
    val export = accessKeyExport(id, name)
    Section(name) {
        if (current)
            Text(stringResource(R.string.current_profile), color = MaterialTheme.colorScheme.primary)
        SelectionContainer { Muted(id.hex()) }
        if (config.removing)
            Text(stringResource(R.string.profile_removing))
        // a device can only be added to the current profile
        UnitStatus(ProfileSyncUnit.syncUnitId(id), R.string.unit_profile, id, if (current) onAddDevice else null)
        Reception(id)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!current)
                Button(onClick = { ui.app.settings.currentProfile = id }) { Text(stringResource(R.string.select_profile)) }
            OutlinedButton(onClick = {
                ui.app.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText(ui.text(R.string.profile_id), id.hex()))
            }) { Text(stringResource(R.string.copy_id)) }
            OutlinedButton(onClick = { dialog = "rename" }) { Text(stringResource(R.string.rename)) }
            OutlinedButton(onClick = export) { Text(stringResource(R.string.export_key)) }
            OutlinedButton(onClick = { dialog = "remove" }) { Text(stringResource(R.string.remove)) }
        }
    }
    val close = { dialog = "" }
    when (dialog) {
        "rename" -> NameDialog(stringResource(R.string.rename), config.profileName, close) {
            ui.run(R.string.rename_failed) { ui.device.setProfileName(id, it) }
        }
        "remove" -> RemoveProfileDialog(id, name, close)
    }
}

/** Shows or saves the access key after a warning. Returns the function to start. */
@Composable
fun accessKeyExport(id: ProfileId, name: String): () -> Unit {
    val ui = LocalUi.current
    var dialog by rememberSaveable { mutableStateOf("") }
    val file = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri: Uri? ->
        if (uri != null)
            ui.run(R.string.export_failed, { ui.message(ui.text(R.string.exported)) }) {
                (ui.app.contentResolver.openOutputStream(uri, "wt") ?: throw IOException(ui.text(R.string.file_unavailable)))
                    .use { it.write(ui.device.exportAccessKey(id)) }
            }
    }
    val close = { dialog = "" }
    when (dialog) {
        "export" -> AlertDialog(onDismissRequest = close, title = { Text(stringResource(R.string.export_key)) },
            text = { Text(stringResource(R.string.export_warning)) },
            confirmButton = {
                TextButton(onClick = { dialog = "code" }) { Text(stringResource(R.string.show_code)) }
                TextButton(onClick = {
                    close()
                    file.launch(name.replace(Regex("[^\\p{L}\\p{N}._-]+"), "_") + ".p2pkey")
                }) { Text(stringResource(R.string.save_file)) }
            },
            dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.cancel)) } })
        "code" -> AccessKeyDialog(id, name, close)
    }
    return { dialog = "export" }
}

/** @param photos what happens to the photos, `null` if nothing */
private class Removal(val profile: ProfileRemoval, val reachable: Boolean, val photos: String?)

@Composable
private fun RemoveProfileDialog(id: ProfileId, name: String, onDismiss: () -> Unit) {
    val ui = LocalUi.current
    val state by deviceValue<Removal?>(id, initial = null) {
        Removal(device.folders.removal(id), device.status.otherDevices(id).state() == OtherDevices.State.CONNECTED,
            consequence(this, device.photoOverview.withoutThisDevice(id), true))
    }
    var photosAccepted by rememberSaveable { mutableStateOf(false) }
    val removal = state ?: return
    if (removal.photos != null && !photosAccepted) {
        AlertDialog(onDismissRequest = onDismiss, title = { Text(stringResource(R.string.photos_not_elsewhere)) },
            text = { Text(removal.photos + "\n\n" + stringResource(R.string.photos_not_elsewhere_help)) },
            confirmButton = {
                TextButton(onClick = { photosAccepted = true }) { Text(stringResource(R.string.continue_anyway)) }
            },
            dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } })
        return
    }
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

private class UnitState(val joining: Boolean, val update: RequiredUpdate, val devices: List<Participant>, val changeable: Set<Participant>,
    val lastUpdated: Map<ParticipantId, Optional<Instant>>, val status: SyncStatus?, val others: OtherDevices?)

/**
 * Shows how the synchronization of a unit is going, and the devices taking part in it.
 *
 * @param owner       the profile of the user it belongs to, the current one if `null`
 * @param onAddDevice offered if there is no other device, unless `null`
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UnitStatus(unitId: FullGuid, type: Int, owner: ProfileId?, onAddDevice: (() -> Unit)?) {
    val ui = LocalUi.current
    val typeName = stringResource(type)
    val state by deviceValue<UnitState?>(unitId, initial = null, poll = true) {
        val profile = currentProfile()
        // must not be read while holding the device lock
        val status = device.network()?.syncCtrl?.status(unitId)
        val update = device.status.requiredUpdate(unitId)
        val others = (owner ?: profile)?.let { device.status.otherDevices(unitId, it) }
        device.reading {
            val unit: OperationBasedSyncUnit<*>? = device.findAnyUnit(unitId)
            val devices = if (unit == null || unit.isJoining || unit.hasLeft() || unit.isExcluded) emptyList()
                else unit.participants()
            UnitState(unit != null && unit.isJoining, update, devices,
                devices.filter { !it.removing() && profile != null &&
                    unit!!.canChangeParticipant(it.id(), profile) }.toSet(),
                device.reception.lastUpdated(unitId, System.currentTimeMillis()), status, others)
        }
    }
    val current = state ?: return
    when {
        current.update == RequiredUpdate.TO_JOIN -> Text(stringResource(R.string.update_to_join_unit, typeName))
        current.update == RequiredUpdate.TO_RECEIVE -> Text(stringResource(R.string.update_to_receive))
        current.joining -> Text(stringResource(R.string.unit_joining, typeName))
    }
    val status = current.status
    current.others?.let {
        Muted(ui.otherDevicesText(it, typeName))
        if (onAddDevice != null && it.state() == OtherDevices.State.SINGLE_DEVICE)
            OutlinedButton(onClick = onAddDevice) { Text(stringResource(R.string.add_device)) }
    }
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
        current.devices.forEach { Device(unitId, it, current.lastUpdated[it.id()], it in current.changeable, typeName) }
}

/**
 * @param lastUpdated null for the device of somebody else. Then, only the changes it has confirmed
 * are known
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Device(unitId: FullGuid, device: Participant, lastUpdated: Optional<Instant>?, changeable: Boolean,
    typeName: String) {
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
    lastUpdated?.orElse(null)?.let {
        Muted(stringResource(R.string.last_updated, dateTime(ui.app, it.toEpochMilli())))
    }
    if (lastUpdated == null && !device.local() && device.acknowledgedMillis() != 0L)
        Muted(stringResource(R.string.last_confirmed, dateTime(ui.app, device.acknowledgedMillis())))
    if (device.outdated())
        Muted(stringResource(R.string.device_outdated))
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
        "remove" -> {
            val photos by produceState<String?>(null) {
                value = withContext(Dispatchers.IO) {
                    consequence(ui, ui.device.photoOverview.withoutDevice(unitId, device.id()), false)
                }
            }
            ConfirmDialog(stringResource(R.string.remove_device_title, device.name()),
                listOfNotNull(photos, stringResource(R.string.remove_device_text, typeName)).joinToString("\n\n"),
                stringResource(R.string.remove), close) {
                change(R.string.remove_failed) { unit, profile -> unit.removeParticipant(device.id(), profile) }
            }
        }
    }
}
