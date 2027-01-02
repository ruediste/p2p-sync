package io.github.ruediste.p2psync.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.github.ruediste.p2psync.folder.DirectoryPath
import com.github.ruediste.p2psync.folder.SharedFolderEntry
import com.github.ruediste.p2psync.folder.SharedFolderStore
import com.github.ruediste.p2psync.identity.FullGuid
import com.github.ruediste.p2psync.identity.ProfileId
import com.github.ruediste.p2psync.sharing.SharedUnitInfo
import com.github.ruediste.p2psync.sharing.SharedUnitMember
import com.github.ruediste.p2psync.sharing.SharedUnitRole
import com.github.ruediste.p2psync.sharing.SharedUnitType
import io.github.ruediste.p2psync.R
import io.github.ruediste.p2psync.modifying
import io.github.ruediste.p2psync.platform.SharedFolderDocumentsProvider
import io.github.ruediste.p2psync.platform.SharedFolderDocumentsProvider.DocumentId
import io.github.ruediste.p2psync.reading
import java.io.IOException

fun roleName(ui: Ui, role: SharedUnitRole, type: SharedUnitType): String = ui.text(when (role) {
    SharedUnitRole.VIEWER -> R.string.role_viewer
    SharedUnitRole.EDITOR -> if (type == SharedUnitType.ALBUM) R.string.role_editor_album else R.string.role_editor
    SharedUnitRole.MANAGER -> if (type == SharedUnitType.ALBUM) R.string.role_manager_album else R.string.role_manager
})

private class SharedFolderList(val profile: ProfileId, val folders: List<SharedUnitInfo>, val onlySelected: Boolean, val free: Long)

@Composable
fun SharedFoldersScreen(padding: PaddingValues, navigation: NavController) {
    val ui = LocalUi.current
    var creating by rememberSaveable { mutableStateOf(false) }
    val state by deviceValue<SharedFolderList?>(initial = null) {
        val profile = currentProfile()
        if (profile == null || !device.hasProfileSyncUnit(profile)) null
        else SharedFolderList(profile, device.folders.list(profile), device.folders.isOnlySelected, device.databaseFile().toFile().usableSpace)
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
private fun Folder(list: SharedFolderList, folder: SharedUnitInfo, navigation: NavController) {
    val ui = LocalUi.current
    var dialog by rememberSaveable { mutableStateOf("") }
    Section(folder.label()) {
        folder.role()?.let { Muted(roleName(ui, it, SharedUnitType.FOLDER)) }
        when (folder.state()) {
            SharedUnitInfo.State.NOT_DOWNLOADED -> R.string.folder_not_downloaded
            SharedUnitInfo.State.LEAVING -> R.string.folder_leaving
            SharedUnitInfo.State.EXCLUDED -> R.string.folder_excluded
            SharedUnitInfo.State.REPLACEABLE -> R.string.folder_replaceable
            else -> null
        }?.let { Text(stringResource(it)) }
        if (folder.state() != SharedUnitInfo.State.NOT_DOWNLOADED)
            UnitStatus(folder.id(), R.string.unit_folder, null) { navigation.navigate("addDevice") }
        if (list.onlySelected)
            SettingSwitch(stringResource(R.string.download_folder), folder.selected()) { selected ->
                if (!selected && folder.state() == SharedUnitInfo.State.AVAILABLE && !folder.otherDevices())
                    dialog = "deselect"
                else
                    ui.run(R.string.action_failed) { ui.device.folders.select(folder.id(), selected) }
            }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (folder.readable())
                Button(onClick = { navigation.navigate("files/${folder.id().hex()}") }) { Text(stringResource(R.string.files)) }
            if (folder.state() == SharedUnitInfo.State.AVAILABLE)
                OutlinedButton(onClick = { navigation.navigate("members/${folder.id().hex()}") }) {
                    Text(stringResource(R.string.members))
                }
            if (folder.state() == SharedUnitInfo.State.REPLACEABLE)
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

private class Directory(val label: String, val path: DirectoryPath, val entries: List<SharedFolderEntry>,
    val hasMore: Boolean, val writable: Boolean)

private val PATH_SAVER = listSaver<DirectoryPath, String>(
    save = { path -> path.parts().flatMap { listOf(it.id().hex(), it.name()) } },
    restore = { saved -> DirectoryPath(saved.chunked(2).map { (id, name) -> DirectoryPath.Part(FullGuid.fromHex(id), name) }) })

/** Identifies the scroll position of a page of a directory. */
private fun pageKey(directory: FullGuid, starts: List<Long>) = "${directory.hex()}/${starts.lastOrNull() ?: -1}"

/** The files of a folder, one directory at a time. */
@Composable
fun FilesScreen(folder: FullGuid, onBack: () -> Unit) {
    val ui = LocalUi.current
    val context = LocalContext.current
    val profile = remember { ui.currentProfile() } ?: return
    var path by rememberSaveable(stateSaver = PATH_SAVER) { mutableStateOf(DirectoryPath.ROOT) }
    val directory = path.directory()
    // for each directory of the path, the positions after which the pages up to the shown one start
    var pages by rememberSaveable { mutableStateOf(mapOf<String, List<Long>>()) }
    val starts = pages[directory.hex()].orEmpty()
    val scrollPositions = rememberSaveableStateHolder()
    var creating by rememberSaveable { mutableStateOf(false) }
    val state by deviceValue<Pair<Boolean, Directory?>>(directory, starts, initial = false to null) {
        val label = device.folders.list(profile).find { it.id() == folder }?.label()
        true to device.reading {
            val unit = device.findFolder(folder)
            if (unit == null || label == null || !unit.canRead(profile))
                return@reading null
            val existing = path.existing(unit.files)
            val entries = unit.files.list(directory, starts.lastOrNull() ?: -1, PAGE_SIZE + 1)
            Directory(label, existing, entries.take(PAGE_SIZE), entries.size > PAGE_SIZE, unit.canWrite(profile))
        }
    }
    val (loaded, current) = state
    LaunchedEffect(loaded, current) {
        // the user could have opened another directory in the meantime
        if (!loaded || path.directory() != directory)
            return@LaunchedEffect
        if (current == null)
            onBack() // the folder is not available anymore
        else {
            if (current.path.directory() != directory) {
                creating = false
                ui.message(ui.text(R.string.directory_deleted, path.name(), current.path.name().ifEmpty { current.label }))
            }
            path = current.path
        }
    }
    val goBack = { if (path.isRoot) onBack() else path = path.parent() }
    BackHandler(!path.isRoot, goBack)

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val target = directory
        if (uris.isNotEmpty()) {
            ui.message(ui.text(R.string.copying))
            ui.run(R.string.add_files_failed, { ui.message(ui.text(R.string.files_added)) }) {
                uris.forEach { addFile(ui, profile, folder, target, it) }
            }
        }
    }
    DetailScreen(current?.label.orEmpty(), goBack, actions = {
        if (current?.writable == true) {
            ActionIcon(R.drawable.ic_new_folder, stringResource(R.string.new_directory), { creating = true })
            ActionIcon(R.drawable.ic_add, stringResource(R.string.add_files), { picker.launch(arrayOf("*/*")) })
        }
    }) { padding ->
        // the parent is read next if the directory was deleted
        if (current == null || current.path.directory() != directory)
            return@DetailScreen
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (!current.path.isRoot)
                PathBar(current.label, current.path) { path = it }
            if (current.entries.isEmpty() && starts.isEmpty())
                EmptyState(stringResource(R.string.directory_empty))
            scrollPositions.SaveableStateProvider(pageKey(directory, starts)) {
                LazyColumn(Modifier.testTag("files")) {
                    if (starts.isNotEmpty())
                        item { TextButton(onClick = { pages = pages + (directory.hex() to starts.dropLast(1)) }) { Text(stringResource(R.string.previous)) } }
                    items(current.entries, key = { it.id().hex() }) { entry ->
                        FileRow(profile, folder, entry, current.writable) {
                            if (entry.directory()) {
                                // starts at the top, also if it was open before
                                scrollPositions.removeState(pageKey(entry.id(), emptyList()))
                                pages = pages - entry.id().hex()
                                path = path.child(entry)
                            } else {
                                val uri = DocumentsContract.buildDocumentUri(SharedFolderDocumentsProvider.AUTHORITY,
                                    DocumentId(profile, folder, entry.id()).toString())
                                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                        (if (current.writable) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
                                try {
                                    context.startActivity(Intent(Intent.ACTION_VIEW)
                                        .setDataAndType(uri, SharedFolderDocumentsProvider.mimeType(entry.name())).addFlags(flags))
                                } catch (e: ActivityNotFoundException) {
                                    ui.message(ui.text(R.string.no_app))
                                }
                            }
                        }
                        HorizontalDivider()
                    }
                    if (current.hasMore)
                        item {
                            TextButton(onClick = {
                                val next = starts + current.entries.last().index()
                                scrollPositions.removeState(pageKey(directory, next))
                                pages = pages + (directory.hex() to next)
                            }) {
                                Text(stringResource(R.string.next))
                            }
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

/** How many parts of a path are shown. The ones before are in a menu. */
private const val PATH_PARTS = 3

/** The path of a directory. Each part can be selected, to go up several levels at once. */
@Composable
private fun PathBar(label: String, path: DirectoryPath, onSelect: (DirectoryPath) -> Unit) {
    val names = listOf(label) + path.parts().map { it.name() }
    val hidden = maxOf(0, names.size - PATH_PARTS)
    var menu by remember { mutableStateOf(false) }
    // the end is visible at first if there is not enough space
    val scroll = remember(path) { ScrollState(0) }
    Row(Modifier.horizontalScroll(scroll, reverseScrolling = true).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (hidden > 0)
            Box {
                val description = stringResource(R.string.path_more)
                TextButton(onClick = { menu = true }) { Text("\u2026", Modifier.semantics { contentDescription = description }) }
                DropdownMenu(menu, { menu = false }) {
                    for (index in 0 until hidden)
                        DropdownMenuItem({ Text(names[index]) }, { menu = false; onSelect(path.first(index)) })
                }
            }
        for (index in hidden until names.size) {
            if (index > 0)
                Muted("/")
            if (index < names.lastIndex)
                TextButton(onClick = { onSelect(path.first(index)) }) { PathPart(names[index]) }
            else
                Box(Modifier.padding(horizontal = 12.dp)) { PathPart(names[index]) }
        }
    }
}

@Composable
private fun PathPart(name: String) =
    Text(name, Modifier.widthIn(max = 200.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)

private fun files(ui: Ui, folder: FullGuid): SharedFolderStore =
    (ui.device.findFolder(folder) ?: throw NoSuchElementException(ui.text(R.string.unit_unavailable))).files

private fun addFile(ui: Ui, profile: ProfileId, folder: FullGuid, directory: FullGuid, uri: Uri) {
    val resolver = ui.app.contentResolver
    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "file"
    (resolver.openInputStream(uri) ?: throw IOException(ui.text(R.string.file_unavailable))).use {
        ui.device.folders.addFile(profile, folder, directory, name.replace('/', '_'), false,
            System.currentTimeMillis() * 1_000_000, it)
    }
}

@Composable
private fun FileRow(profile: ProfileId, folder: FullGuid, entry: SharedFolderEntry, writable: Boolean, onOpen: () -> Unit) {
    val ui = LocalUi.current
    var menu by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf("") }
    val saveCopy = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(SharedFolderDocumentsProvider.mimeType(entry.name()))) { uri ->
        if (uri != null)
            ui.run(R.string.save_copy_failed, { ui.message(ui.text(R.string.copy_saved)) }) {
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
                        DropdownMenuItem({ Text(stringResource(R.string.save_copy)) }, { menu = false; saveCopy.launch(entry.name()) })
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

private class Members(val members: List<SharedUnitMember>, val canManage: Boolean,
    val names: Map<ProfileId, String>)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MembersScreen(folder: FullGuid, type: SharedUnitType, onInvite: () -> Unit, onBack: () -> Unit) {
    val ui = LocalUi.current
    val profile = remember { ui.currentProfile() } ?: return
    val state by deviceValue<Pair<Boolean, Members?>>(folder, initial = false to null) {
        val units = device.sharedUnits(type)
        val info = units.list(profile).find { it.id() == folder && it.state() == SharedUnitInfo.State.AVAILABLE }
        true to info?.let {
            Members(units.members(profile, folder), units.canManage(profile, folder), names(profile))
        }
    }
    val (loaded, current) = state
    LaunchedEffect(loaded, current == null) { if (loaded && current == null) onBack() }
    DetailScreen(stringResource(R.string.members), onBack) { padding ->
        if (current == null)
            return@DetailScreen
        ScrollColumn(padding) {
            if (type == SharedUnitType.ALBUM)
                Muted(stringResource(R.string.album_members_help))
            for (member in current.members)
                Member(profile, folder, type, member, shortName(ui, current.names, member.profile()), current.canManage)
            if (current.canManage)
                Button(onClick = onInvite) { Text(stringResource(R.string.invite)) }
        }
    }
}

@Composable
fun RoleChoice(role: SharedUnitRole, type: SharedUnitType, onChange: (SharedUnitRole) -> Unit) {
    val ui = LocalUi.current
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }) { Text(roleName(ui, role, type)) }
        DropdownMenu(expanded, { expanded = false }) {
            for (value in SharedUnitRole.entries)
                DropdownMenuItem({ Text(roleName(ui, value, type)) }, { expanded = false; if (value != role) onChange(value) })
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Member(profile: ProfileId, folder: FullGuid, type: SharedUnitType, member: SharedUnitMember, name: String, canManage: Boolean) {
    val ui = LocalUi.current
    var removing by rememberSaveable { mutableStateOf(false) }
    Section(name) {
        Muted(if (member.devices().isEmpty()) stringResource(R.string.not_accepted)
            else stringResource(R.string.member_devices, member.devices().joinToString(", ")))
        if (canManage && member.profile() != profile)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RoleChoice(member.role(), type) {
                    ui.run(R.string.action_failed) { ui.device.sharedUnits(type).setRole(profile, folder, member.profile(), it) }
                }
                TextButton(onClick = { removing = true }) { Text(stringResource(R.string.remove)) }
            }
        else
            Text(roleName(ui, member.role(), type))
    }
    if (removing) {
        fun remove() = ui.run(R.string.remove_failed) {
            ui.device.sharedUnits(type).removeMember(profile, folder, member.profile())
        }
        if (type == SharedUnitType.ALBUM)
            RemoveAlbumMemberDialog(profile, folder, member.profile(), name, { removing = false }, ::remove)
        else
            ConfirmDialog(stringResource(R.string.remove_member_title, name), stringResource(R.string.remove_member_text),
                stringResource(R.string.remove), { removing = false }, ::remove)
    }
}
