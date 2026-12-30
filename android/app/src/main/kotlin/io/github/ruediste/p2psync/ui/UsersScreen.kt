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
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import com.github.ruediste.p2psync.identity.FullGuid
import com.github.ruediste.p2psync.identity.UserId
import com.github.ruediste.p2psync.proto.Node.NodeUserConfigurationProto
import com.github.ruediste.p2psync.sync.OperationBasedSyncUnit
import com.github.ruediste.p2psync.sync.Participant
import com.github.ruediste.p2psync.sync.SyncStatus
import com.github.ruediste.p2psync.user.NodeUserConfigs
import com.github.ruediste.p2psync.user.UserSyncUnit
import io.github.ruediste.p2psync.R
import io.github.ruediste.p2psync.modifying
import io.github.ruediste.p2psync.reading
import java.io.IOException

/** Shown until there is a user. */
@Composable
fun SetupScreen() {
    val ui = LocalUi.current
    Scaffold(snackbarHost = { SnackbarHost(ui.snackbars) }) { padding ->
        ScrollColumn(padding) {
            Text(stringResource(R.string.welcome), style = androidx.compose.material3.MaterialTheme.typography.headlineMedium)
            Text(stringResource(R.string.welcome_text))
            AddUser(first = true)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddUser(first: Boolean) {
    val ui = LocalUi.current
    // explained by the welcome text
    val requestPermissions = permissionRequest()
    val added = { if (first) requestPermissions() }
    var label by rememberSaveable { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null)
            ui.run(R.string.import_failed, added) {
                val data = ui.app.contentResolver.openInputStream(uri)?.use { it.readNBytes(MAX_KEY_FILE_BYTES) }
                    ?: throw IOException(ui.text(R.string.file_unavailable))
                val user = ui.node.importUserKeyPair(data)
                ui.app.settings.currentUser = user
            }
    }
    var scanning by rememberSaveable { mutableStateOf(false) }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) scanning = true else ui.message(ui.text(R.string.scan_not_permitted))
    }
    Section(stringResource(R.string.create_user)) {
        Muted(stringResource(R.string.create_user_text))
        OutlinedTextField(label, { label = it }, Modifier.fillMaxWidth().testTag("userLabel"),
            label = { Text(stringResource(R.string.name)) }, singleLine = true)
        Button(enabled = label.isNotBlank(), onClick = {
            val name = label.trim()
            ui.run(R.string.create_user_failed, { label = ""; added() }) {
                ui.app.settings.currentUser = ui.node.createUser(name)
            }
        }) { Text(stringResource(R.string.create_user)) }
    }
    Section(stringResource(R.string.import_user)) {
        Muted(stringResource(R.string.import_user_text))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (ui.app.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY))
                Button(onClick = { camera.launch(Manifest.permission.CAMERA) }) { Text(stringResource(R.string.scan_code)) }
            OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text(stringResource(R.string.import_key)) }
        }
    }
    if (scanning)
        ScanUserDialog({ scanning = false }) { exported ->
            scanning = false
            ui.run(R.string.import_failed, { ui.message(ui.text(R.string.user_imported)); added() }) {
                ui.app.settings.currentUser = ui.node.importUserKeyPair(exported)
            }
        }
}

private const val MAX_KEY_FILE_BYTES = 1024 * 1024

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UsersScreen(padding: PaddingValues) {
    val ui = LocalUi.current
    val users by nodeValue(initial = emptyList<NodeUserConfigurationProto>()) { node.userConfigurations() }
    val current by nodeValue<UserId?>(initial = null) { currentUser() }
    ScrollColumn(padding) {
        for (config in users) {
            val id = remember(config) { NodeUserConfigs.userId(config) }
            User(id, config, id == current)
        }
        AddUser(first = false)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun User(id: UserId, config: NodeUserConfigurationProto, current: Boolean) {
    val ui = LocalUi.current
    val name = displayName(ui, config)
    var dialog by rememberSaveable { mutableStateOf("") }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri: Uri? ->
        if (uri != null)
            ui.run(R.string.export_failed, { ui.message(ui.text(R.string.exported)) }) {
                (ui.app.contentResolver.openOutputStream(uri, "wt") ?: throw IOException(ui.text(R.string.file_unavailable)))
                    .use { it.write(ui.node.exportUserKeyPair(id)) }
            }
    }
    Section(name) {
        if (current)
            Text(stringResource(R.string.current_user), color = androidx.compose.material3.MaterialTheme.colorScheme.primary)
        SelectionContainer { Muted(id.hex()) }
        if (config.removing)
            Text(stringResource(R.string.user_removing))
        UnitStatus(UserSyncUnit.syncUnitId(id), R.string.unit_user)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!current)
                Button(onClick = { ui.app.settings.currentUser = id }) { Text(stringResource(R.string.select_user)) }
            OutlinedButton(onClick = {
                ui.app.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText(ui.text(R.string.user_id), id.hex()))
            }) { Text(stringResource(R.string.copy_id)) }
            OutlinedButton(onClick = { dialog = "rename" }) { Text(stringResource(R.string.rename)) }
            OutlinedButton(onClick = { dialog = "export" }) { Text(stringResource(R.string.export_key)) }
            OutlinedButton(onClick = { dialog = "remove" }) { Text(stringResource(R.string.remove)) }
        }
    }
    val close = { dialog = "" }
    when (dialog) {
        "rename" -> NameDialog(stringResource(R.string.rename), config.userLabel, close) {
            ui.run(R.string.rename_failed) { ui.node.setUserLabel(id, it) }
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
        "code" -> UserCodeDialog(id, name, close)
        "remove" -> RemoveUserDialog(id, name, close)
    }
}

private class Removal(val otherNodes: Boolean, val reachable: Boolean, val onlyCopy: Boolean)

@Composable
private fun RemoveUserDialog(id: UserId, name: String, onDismiss: () -> Unit) {
    val ui = LocalUi.current
    val state by nodeValue<Removal?>(id, initial = null) {
        val network = node.network()
        Removal(node.folders.hasOtherNodes(id), (network?.syncCtrl?.status(id)?.nodes() ?: 0) > 0,
            node.folders.hasOnlyCopy(id))
    }
    val removal = state ?: return
    val removeNow = { ui.run(R.string.remove_failed) { ui.node.removeUser(id) } }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(stringResource(R.string.remove_user_title, name)) },
        text = {
            Text(listOfNotNull(
                stringResource(when {
                    !removal.otherNodes -> R.string.remove_user_only
                    removal.reachable -> R.string.remove_user_reachable
                    else -> R.string.remove_user_unreachable
                }),
                if (removal.onlyCopy) stringResource(R.string.folders_lost) else null).joinToString("\n\n"))
        },
        confirmButton = {
            if (removal.otherNodes)
                TextButton(onClick = {
                    onDismiss()
                    ui.run(R.string.remove_failed) { ui.node.folders.startRemovingUser(id) }
                }) { Text(stringResource(if (removal.reachable) R.string.remove else R.string.wait)) }
            if (!removal.otherNodes || !removal.reachable)
                TextButton(onClick = { onDismiss(); removeNow() }) {
                    Text(stringResource(if (removal.otherNodes) R.string.remove_now else R.string.remove))
                }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } })
}

private class UnitState(val joining: Boolean, val nodes: List<Participant>, val changeable: Set<Participant>,
    val status: SyncStatus?)

/** Shows how the synchronization of a unit is going, and the nodes taking part in it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UnitStatus(unitId: FullGuid, type: Int) {
    val ui = LocalUi.current
    val typeName = stringResource(type)
    val state by nodeValue<UnitState?>(unitId, initial = null, poll = true) {
        val user = currentUser()
        // must not be read while holding the node lock
        val status = node.network()?.syncCtrl?.status(unitId)
        node.reading {
            val unit: OperationBasedSyncUnit<*>? = node.findAnyUnit(unitId)
            val nodes = if (unit == null || unit.isJoining || unit.hasLeft() || unit.isExcluded) emptyList()
                else unit.participants()
            UnitState(unit != null && unit.isJoining, nodes,
                nodes.filter { !it.removing() && user != null &&
                    unit!!.canChangeParticipant(it.id(), user) }.toSet(), status)
        }
    }
    val current = state ?: return
    if (current.joining)
        Text(stringResource(R.string.unit_joining, typeName))
    val status = current.status
    Muted(if (status == null) stringResource(R.string.not_connected)
        else if (status.nodes() == 0) stringResource(R.string.no_other_node)
        else pluralStringResource(R.plurals.other_nodes, status.nodes(), status.nodes()))
    if (status != null) {
        status.transfer()?.let {
            Muted(stringResource(R.string.receiving, it.operations(), size(ui.app, it.bytes())))
        }
        status.lastCompleted()?.let {
            Muted(stringResource(R.string.last_synchronized, dateTime(ui.app, it.toEpochMilli())))
        }
        status.lostSupplier()?.let { lost ->
            Text(stringResource(R.string.lost_supplier, lost.nodeName()))
            if (lost.otherAvailable())
                OutlinedButton(onClick = {
                    ui.run(R.string.action_failed) { ui.node.network()?.syncCtrl?.switchSupplier(unitId) }
                }) { Text(stringResource(R.string.use_other_node)) }
        }
        status.problem()?.let { Text(it, color = androidx.compose.material3.MaterialTheme.colorScheme.error) }
    }
    var expanded by rememberSaveable { mutableStateOf(false) }
    if (current.nodes.isNotEmpty())
        TextButton(onClick = { expanded = !expanded }) {
            Text(pluralStringResource(R.plurals.nodes, current.nodes.size, current.nodes.size))
        }
    if (expanded)
        current.nodes.forEach { Node(unitId, it, it in current.changeable, typeName) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Node(unitId: FullGuid, node: Participant, changeable: Boolean, typeName: String) {
    val ui = LocalUi.current
    var dialog by remember { mutableStateOf("") }
    fun change(failure: Int, action: (OperationBasedSyncUnit<*>, UserId) -> Unit) = ui.run(failure) {
        val user = ui.currentUser() ?: return@run
        ui.node.modifying {
            val unit: OperationBasedSyncUnit<*>? = ui.node.findAnyUnit(unitId)
            require(unit != null && !unit.isJoining && !unit.hasLeft()) { ui.text(R.string.unit_unavailable) }
            action(unit, user)
        }
    }
    Text(if (node.local()) stringResource(R.string.this_node, node.name()) else node.name())
    if (!node.local() && node.acknowledgedMillis() != 0L)
        Muted(stringResource(R.string.last_confirmed, dateTime(ui.app, node.acknowledgedMillis())))
    if (node.removing())
        Muted(stringResource(R.string.node_removing))
    if (changeable)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { dialog = "rename" }) { Text(stringResource(R.string.rename)) }
            if (!node.local())
                TextButton(onClick = { dialog = "remove" }) { Text(stringResource(R.string.remove)) }
        }
    val close = { dialog = "" }
    when (dialog) {
        "rename" -> NameDialog(stringResource(R.string.rename), node.name(), close) { name ->
            change(R.string.rename_failed) { unit, user -> unit.renameParticipant(node.id(), name, user) }
        }
        "remove" -> ConfirmDialog(stringResource(R.string.remove_node_title, node.name()),
            stringResource(R.string.remove_node_text, typeName), stringResource(R.string.remove), close) {
            change(R.string.remove_failed) { unit, user -> unit.removeParticipant(node.id(), user) }
        }
    }
}
