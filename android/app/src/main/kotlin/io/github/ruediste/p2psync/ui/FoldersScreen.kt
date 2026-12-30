package io.github.ruediste.p2psync.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.github.ruediste.p2psync.folder.FolderEntry
import com.github.ruediste.p2psync.folder.FolderInfo
import com.github.ruediste.p2psync.folder.FolderMember
import com.github.ruediste.p2psync.folder.FolderRole
import com.github.ruediste.p2psync.folder.FolderStore
import com.github.ruediste.p2psync.identity.FullGuid
import com.github.ruediste.p2psync.identity.ProfileId
import io.github.ruediste.p2psync.R
import io.github.ruediste.p2psync.modifying
import io.github.ruediste.p2psync.platform.FolderDocumentsProvider
import io.github.ruediste.p2psync.platform.FolderDocumentsProvider.DocumentId
import io.github.ruediste.p2psync.reading
import java.io.IOException

fun roleName(ui: Ui, role: FolderRole): String = ui.text(when (role) {
    FolderRole.READER -> R.string.role_reader
    FolderRole.WRITER -> R.string.role_writer
    FolderRole.MANAGER -> R.string.role_manager
})

private class FolderList(val profile: ProfileId, val folders: List<FolderInfo>, val onlySelected: Boolean, val free: Long)

@Composable
fun FoldersScreen(padding: PaddingValues, navigation: NavController) {
    val ui = LocalUi.current
    var creating by rememberSaveable { mutableStateOf(false) }
    val state by deviceValue<FolderList?>(initial = null) {
        val profile = currentProfile()
        if (profile == null || !device.hasProfileSyncUnit(profile)) null
        else FolderList(profile, device.folders.list(profile), device.folders.isOnlySelected, device.databaseFile().toFile().usableSpace)
    }
    val available by deviceValue(initial = true) { currentProfile()?.let { device.hasProfileSyncUnit(it) } ?: false }
    if (!available) {
        EmptyState(stringResource(R.string.data_unavailable), Modifier.padding(padding))
        return
    }
    val current = state ?: return
    ScrollColumn(padding) {
        Muted(stringResource(R.string.folders_help))
        Button(onClick = { creating = true }) { Text(stringResource(R.string.create_folder)) }
        for (folder in current.folders)
            Folder(current, folder, navigation)
        Section(stringResource(R.string.download)) {
            SettingSwitch(stringResource(R.string.only_selected), current.onlySelected) {
                ui.run(R.string.action_failed) { ui.device.folders.isOnlySelected = it }
            }
            Muted(stringResource(R.string.free_space, size(ui.app, current.free)))
        }
    }
    if (creating)
        NameDialog(stringResource(R.string.create_folder), "", { creating = false }) {
            ui.run(R.string.create_folder_failed) { ui.device.folders.create(current.profile, it) }
        }
}

@Composable
fun SettingSwitch(label: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) =
    Row(Modifier.fillMaxWidth().clickable(enabled, role = androidx.compose.ui.semantics.Role.Switch) { onChange(!checked) },
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f).padding(end = 16.dp))
        Switch(checked, null, enabled = enabled)
    }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Folder(list: FolderList, folder: FolderInfo, navigation: NavController) {
    val ui = LocalUi.current
    var dialog by rememberSaveable { mutableStateOf("") }
    Section(folder.label()) {
        folder.role()?.let { Muted(roleName(ui, it)) }
        when (folder.state()) {
            FolderInfo.State.NOT_DOWNLOADED -> R.string.folder_not_downloaded
            FolderInfo.State.LEAVING -> R.string.folder_leaving
            FolderInfo.State.EXCLUDED -> R.string.folder_excluded
            FolderInfo.State.REPLACEABLE -> R.string.folder_replaceable
            else -> null
        }?.let { Text(stringResource(it)) }
        if (folder.state() != FolderInfo.State.NOT_DOWNLOADED)
            UnitStatus(folder.id(), R.string.unit_folder)
        if (list.onlySelected)
            SettingSwitch(stringResource(R.string.download_folder), folder.selected()) { selected ->
                if (!selected && folder.state() == FolderInfo.State.AVAILABLE && !folder.otherDevices())
                    dialog = "deselect"
                else
                    ui.run(R.string.action_failed) { ui.device.folders.select(folder.id(), selected) }
            }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (folder.readable())
                Button(onClick = { navigation.navigate("files/${folder.id().hex()}") }) { Text(stringResource(R.string.files)) }
            if (folder.state() == FolderInfo.State.AVAILABLE)
                OutlinedButton(onClick = { navigation.navigate("members/${folder.id().hex()}") }) {
                    Text(stringResource(R.string.members))
                }
            if (folder.state() == FolderInfo.State.REPLACEABLE)
                OutlinedButton(onClick = { dialog = "replace" }) { Text(stringResource(R.string.replace_copy)) }
            TextButton(onClick = { dialog = "rename" }) { Text(stringResource(R.string.rename)) }
            TextButton(onClick = { dialog = "remove" }) { Text(stringResource(R.string.remove)) }
        }
    }
    val close = { dialog = "" }
    when (dialog) {
        "rename" -> NameDialog(stringResource(R.string.rename), folder.label(), close) {
            ui.run(R.string.rename_failed) { ui.device.folders.setLabel(list.profile, folder.id(), it) }
        }
        "remove" -> ConfirmDialog(stringResource(R.string.remove_folder_title, folder.label()),
            stringResource(R.string.remove_folder_text), stringResource(R.string.remove), close) {
            ui.run(R.string.remove_failed) { ui.device.folders.remove(list.profile, folder.id()) }
        }
        "deselect" -> ConfirmDialog(stringResource(R.string.remove_files_title, folder.label()),
            stringResource(R.string.remove_files_text), stringResource(R.string.remove), close) {
            ui.run(R.string.action_failed) { ui.device.folders.select(folder.id(), false) }
        }
        "replace" -> ConfirmDialog(stringResource(R.string.replace_copy), stringResource(R.string.replace_copy_text),
            stringResource(R.string.replace_copy), close) {
            ui.run(R.string.action_failed) { ui.device.folders.replaceCopy(folder.id()) }
        }
    }
}

private const val PAGE_SIZE = 100

private class Directory(val label: String, val path: String, val parent: FullGuid?, val entries: List<FolderEntry>,
    val hasMore: Boolean, val writable: Boolean)

/** The files of a folder, one directory at a time. */
@Composable
fun FilesScreen(folder: FullGuid, onBack: () -> Unit) {
    val ui = LocalUi.current
    val context = LocalContext.current
    val profile = remember { ui.currentProfile() } ?: return
    var directory by rememberSaveable(stateSaver = androidx.compose.runtime.saveable.Saver<FullGuid, String>(
        { it.hex() }, { FullGuid.fromHex(it) })) { mutableStateOf(FolderStore.ROOT) }
    // the positions after which the pages up to the shown one start
    var starts by remember(directory) { mutableStateOf(listOf<Long>()) }
    var creating by rememberSaveable { mutableStateOf(false) }
    val state by deviceValue<Pair<Boolean, Directory?>>(directory, starts, initial = false to null) {
        val label = device.folders.list(profile).find { it.id() == folder }?.label()
        true to device.reading {
            val unit = device.findFolder(folder)
            val shown = unit?.files?.get(directory)
            if (unit == null || shown == null || label == null || !unit.canRead(profile))
                return@reading null
            val names = ArrayDeque<String>()
            var current: FolderEntry = shown
            while (current.id() != FolderStore.ROOT) {
                names.addFirst(current.name())
                current = unit.files.get(current.parent())
            }
            val entries = unit.files.list(directory, starts.lastOrNull() ?: -1, PAGE_SIZE + 1)
            Directory(label, names.joinToString("/"), if (directory == FolderStore.ROOT) null else shown.parent(),
                entries.take(PAGE_SIZE), entries.size > PAGE_SIZE, unit.canWrite(profile))
        }
    }
    val (loaded, current) = state
    LaunchedEffect(loaded, current == null) {
        // deleted by another device, or the folder is not available anymore
        if (loaded && current == null)
            if (directory == FolderStore.ROOT) onBack() else directory = FolderStore.ROOT
    }
    BackHandler(current?.parent != null) { directory = current!!.parent!! }

    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val target = directory
        if (uris.isNotEmpty()) {
            ui.message(ui.text(R.string.copying))
            ui.run(R.string.import_file_failed, { ui.message(ui.text(R.string.imported)) }) {
                uris.forEach { import(ui, profile, folder, target, it) }
            }
        }
    }
    DetailScreen(current?.label.orEmpty(), onBack, actions = {
        if (current?.writable == true) {
            ActionIcon(R.drawable.ic_new_folder, stringResource(R.string.new_directory), { creating = true })
            ActionIcon(R.drawable.ic_add, stringResource(R.string.import_files), { importer.launch(arrayOf("*/*")) })
        }
    }) { padding ->
        if (current == null)
            return@DetailScreen
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (current.path.isNotEmpty())
                Muted(current.path, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            if (current.entries.isEmpty() && starts.isEmpty())
                EmptyState(stringResource(R.string.directory_empty))
            LazyColumn {
                if (starts.isNotEmpty())
                    item { TextButton(onClick = { starts = starts.dropLast(1) }) { Text(stringResource(R.string.previous)) } }
                items(current.entries, key = { it.id().hex() }) { entry ->
                    FileRow(profile, folder, entry, current.writable) {
                        if (entry.directory())
                            directory = entry.id()
                        else {
                            val uri = DocumentsContract.buildDocumentUri(FolderDocumentsProvider.AUTHORITY,
                                DocumentId(profile, folder, entry.id()).toString())
                            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                    (if (current.writable) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
                            try {
                                context.startActivity(Intent(Intent.ACTION_VIEW)
                                    .setDataAndType(uri, FolderDocumentsProvider.mimeType(entry.name())).addFlags(flags))
                            } catch (e: ActivityNotFoundException) {
                                ui.message(ui.text(R.string.no_app))
                            }
                        }
                    }
                    HorizontalDivider()
                }
                if (current.hasMore)
                    item {
                        TextButton(onClick = { starts = starts + current.entries.last().index() }) {
                            Text(stringResource(R.string.next))
                        }
                    }
            }
        }
    }
    if (creating)
        NameDialog(stringResource(R.string.new_directory), "", { creating = false }) {
            ui.run(R.string.create_folder_failed) {
                ui.device.modifying { files(ui, folder).createDirectory(profile, directory, it) }
            }
        }
}

private fun files(ui: Ui, folder: FullGuid): FolderStore =
    (ui.device.findFolder(folder) ?: throw NoSuchElementException(ui.text(R.string.unit_unavailable))).files

private fun import(ui: Ui, profile: ProfileId, folder: FullGuid, directory: FullGuid, uri: Uri) {
    val resolver = ui.app.contentResolver
    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "file"
    (resolver.openInputStream(uri) ?: throw IOException(ui.text(R.string.file_unavailable))).use {
        ui.device.folders.importFile(profile, folder, directory, name.replace('/', '_'), false,
            System.currentTimeMillis() * 1_000_000, it)
    }
}

@Composable
private fun FileRow(profile: ProfileId, folder: FullGuid, entry: FolderEntry, writable: Boolean, onOpen: () -> Unit) {
    val ui = LocalUi.current
    var menu by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf("") }
    val export = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(FolderDocumentsProvider.mimeType(entry.name()))) { uri ->
        if (uri != null)
            ui.run(R.string.export_failed, { ui.message(ui.text(R.string.exported)) }) {
                (ui.app.contentResolver.openOutputStream(uri, "wt") ?: throw IOException(ui.text(R.string.file_unavailable)))
                    .use { ui.device.folders.writeFile(folder, entry.id(), it) }
            }
    }
    ListItem(
        leadingContent = {
            Icon(painterResource(if (entry.directory()) R.drawable.ic_folder else R.drawable.ic_file),
                if (entry.directory()) stringResource(R.string.directory) else null)
        },
        headlineContent = { Text(entry.name(), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = if (entry.directory()) null else ({
            Text("${size(ui.app, entry.size())}, ${dateTime(ui.app, entry.modificationNanos() / 1_000_000)}")
        }),
        trailingContent = {
            Box {
                ActionIcon(R.drawable.ic_more, stringResource(R.string.more, entry.name()), { menu = true })
                DropdownMenu(menu, { menu = false }) {
                    if (!entry.directory())
                        DropdownMenuItem({ Text(stringResource(R.string.export)) }, { menu = false; export.launch(entry.name()) })
                    if (writable) {
                        DropdownMenuItem({ Text(stringResource(R.string.rename)) }, { menu = false; dialog = "rename" })
                        DropdownMenuItem({ Text(stringResource(R.string.delete)) }, { menu = false; dialog = "delete" })
                    }
                }
            }
        },
        modifier = Modifier.clickable(onClick = onOpen))
    when (dialog) {
        "rename" -> NameDialog(stringResource(R.string.rename), entry.name(), { dialog = "" }) { name ->
            if (name != entry.name())
                ui.run(R.string.rename_failed) {
                    ui.device.modifying { files(ui, folder).move(profile, entry.id(), entry.parent(), name) }
                }
        }
        "delete" -> ConfirmDialog(stringResource(R.string.delete_file_title, entry.name()),
            stringResource(R.string.delete_everywhere), stringResource(R.string.delete), { dialog = "" }) {
            ui.run(R.string.delete_failed) { ui.device.modifying { files(ui, folder).delete(profile, entry.id()) } }
        }
    }
}

private class Members(val label: String, val members: List<FolderMember>, val canManage: Boolean,
    val names: Map<ProfileId, String>)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MembersScreen(folder: FullGuid, onBack: () -> Unit) {
    val ui = LocalUi.current
    val profile = remember { ui.currentProfile() } ?: return
    val state by deviceValue<Pair<Boolean, Members?>>(folder, initial = false to null) {
        val info = device.folders.list(profile).find { it.id() == folder && it.state() == FolderInfo.State.AVAILABLE }
        true to info?.let {
            Members(it.label(), device.folders.members(profile, folder), device.folders.canManage(profile, folder), names(profile))
        }
    }
    val (loaded, current) = state
    LaunchedEffect(loaded, current == null) { if (loaded && current == null) onBack() }
    DetailScreen(stringResource(R.string.members), onBack) { padding ->
        if (current == null)
            return@DetailScreen
        ScrollColumn(padding) {
            for (member in current.members)
                Member(profile, folder, member, shortName(ui, current.names, member.profile()), current.canManage)
            if (current.canManage)
                Invite(profile, folder, current)
        }
    }
}

@Composable
private fun RoleChoice(role: FolderRole, onChange: (FolderRole) -> Unit) {
    val ui = LocalUi.current
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }) { Text(roleName(ui, role)) }
        DropdownMenu(expanded, { expanded = false }) {
            for (value in FolderRole.entries)
                DropdownMenuItem({ Text(roleName(ui, value)) }, { expanded = false; if (value != role) onChange(value) })
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Member(profile: ProfileId, folder: FullGuid, member: FolderMember, name: String, canManage: Boolean) {
    val ui = LocalUi.current
    var removing by rememberSaveable { mutableStateOf(false) }
    Section(name) {
        Muted(if (member.devices().isEmpty()) stringResource(R.string.not_accepted)
            else stringResource(R.string.member_devices, member.devices().joinToString(", ")))
        if (canManage && member.profile() != profile)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RoleChoice(member.role()) {
                    ui.run(R.string.action_failed) { ui.device.folders.setRole(profile, folder, member.profile(), it) }
                }
                TextButton(onClick = { removing = true }) { Text(stringResource(R.string.remove)) }
            }
        else
            Text(roleName(ui, member.role()))
    }
    if (removing)
        ConfirmDialog(stringResource(R.string.remove_member_title, name), stringResource(R.string.remove_member_text),
            stringResource(R.string.remove), { removing = false }) {
            ui.run(R.string.remove_failed) { ui.device.folders.removeMember(profile, folder, member.profile()) }
        }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Invite(profile: ProfileId, folder: FullGuid, current: Members) {
    val ui = LocalUi.current
    val candidates = current.names.filterKeys { id -> current.members.none { it.profile() == id } }.toList()
    var role by rememberSaveable { mutableStateOf(FolderRole.WRITER) }
    var expanded by remember { mutableStateOf(false) }
    var selection by remember { mutableIntStateOf(0) }
    Section(stringResource(R.string.invite)) {
        if (candidates.isEmpty()) {
            Muted(stringResource(R.string.no_candidates))
            return@Section
        }
        val (invited, name) = candidates[selection.coerceIn(candidates.indices)]
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box {
                OutlinedButton(onClick = { expanded = true }) { Text(name) }
                DropdownMenu(expanded, { expanded = false }) {
                    candidates.forEachIndexed { index, (_, label) ->
                        DropdownMenuItem({ Text(label) }, { selection = index; expanded = false })
                    }
                }
            }
            RoleChoice(role) { role = it }
        }
        Button(onClick = {
            ui.run(R.string.action_failed, { ui.message(ui.text(R.string.invited, name)) }) {
                ui.device.folders.invite(profile, folder, invited, role, ui.text(R.string.invite_text, current.label))
            }
        }) { Text(stringResource(R.string.invite)) }
    }
}
