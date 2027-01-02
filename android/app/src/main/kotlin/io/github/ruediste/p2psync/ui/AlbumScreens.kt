package io.github.ruediste.p2psync.ui

import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.annotation.PluralsRes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.github.ruediste.p2psync.device.DeviceHaltedException
import com.github.ruediste.p2psync.identity.FullGuid
import com.github.ruediste.p2psync.identity.ProfileId
import com.github.ruediste.p2psync.photo.PhotoAlbumService.Album
import com.github.ruediste.p2psync.photo.PhotoAlbumService.OpenInvitation
import com.github.ruediste.p2psync.photo.PhotoCollection
import com.github.ruediste.p2psync.photo.PhotoHash
import com.github.ruediste.p2psync.photo.PhotoService.AddObserver
import com.github.ruediste.p2psync.photo.PhotoService.AddResult
import com.github.ruediste.p2psync.photo.PhotoService.PhotoFile
import com.github.ruediste.p2psync.photo.PhotoTimeline
import com.github.ruediste.p2psync.sharing.SharedUnitInfo
import com.github.ruediste.p2psync.sharing.SharedUnitInfo.State
import io.github.ruediste.p2psync.R
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// ----------------------------------------------------------------------
// List
// ----------------------------------------------------------------------

private fun problem(state: State): Int? = when (state) {
    State.NOT_DOWNLOADED, State.JOINING -> R.string.album_joining
    State.LEAVING -> R.string.album_leaving
    State.EXCLUDED -> R.string.album_excluded
    State.REPLACEABLE -> R.string.album_replaceable
    State.AVAILABLE -> null
}

/** The number of photos, whose album it is, and with how many people it is shared. */
@Composable
private fun summary(album: Album): String {
    val members = album.info().members()
    return pluralStringResource(R.plurals.album_photos, album.photos(), album.photos()) + ", " + when {
        !album.isOwn -> stringResource(R.string.album_from, LocalUi.current.describe(album.owner())) + ", " +
                pluralStringResource(R.plurals.album_members, members, members)
        members > 1 -> pluralStringResource(R.plurals.album_shared_with, members - 1, members - 1)
        else -> stringResource(R.string.album_not_shared)
    }
}

private class Albums(val profile: ProfileId, val albums: List<Album>, val invitations: List<OpenInvitation>)

/** The albums of the current profile, and the invitations which are not answered yet. */
@Composable
fun AlbumList(navigation: NavController) {
    val ui = LocalUi.current
    val cache = rememberCache()
    var creating by rememberSaveable { mutableStateOf(false) }
    val state by deviceValue<Albums?>(initial = null) {
        currentProfile()?.let { Albums(it, device.albums.albums(it), device.albums.openInvitations(it)) }
    }
    val current = state ?: return
    val profile = current.profile
    val list = key(profile) { rememberLazyListState() }
    LazyColumn(Modifier.fillMaxSize(), list) {
        items(current.invitations, key = { "invitation " + it.invite().folder().hex() }) {
            Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("albumInvitation")) {
                Column(Modifier.padding(16.dp)) {
                    Invite(profile, it.invite(), ui.describe(it.sender()), received = true, initiallyAccepted = false)
                }
            }
        }
        item {
            Column(Modifier.fillMaxWidth().padding(16.dp), Arrangement.spacedBy(8.dp)) {
                Muted(stringResource(R.string.albums_help))
                OutlinedButton(onClick = { creating = true }) { Text(stringResource(R.string.new_album)) }
            }
        }
        items(current.albums, key = { it.info().id().hex() }) { album ->
            val info = album.info()
            ListItem({ Text(info.label(), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                Modifier.clickable { navigation.navigate("album/${info.id().hex()}") }.testTag("album"),
                supportingContent = {
                    Text(problem(info.state())?.let { stringResource(it) } ?: summary(album))
                },
                leadingContent = {
                    val cover = album.cover()
                    Thumbnail(if (cover == null) null else thumbnail(cache, PhotoCollection.album(profile, info.id()), cover),
                        "", Modifier.size(56.dp))
                })
            HorizontalDivider()
        }
    }
    if (creating)
        NameDialog(stringResource(R.string.new_album), "", { creating = false }) {
            ui.run(R.string.create_album_failed) { ui.device.albums.create(profile, it) }
        }
}

// ----------------------------------------------------------------------
// Album
// ----------------------------------------------------------------------

private class AlbumContent(val collection: PhotoCollection, val album: Album, val timeline: PhotoTimeline,
    val canAdd: Boolean, val previews: Boolean) {
    val info: SharedUnitInfo = album.info()
}

/** The photos of an album. Pressing one for some time starts selecting several of them. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AlbumScreen(album: FullGuid, navigation: NavController, onBack: () -> Unit) {
    val ui = LocalUi.current
    val context = LocalContext.current
    val cache = rememberCache()
    val profile = remember { ui.currentProfile() } ?: return
    val state by deviceValue<Pair<Boolean, AlbumContent?>>(album, initial = false to null) {
        val collection = PhotoCollection.album(profile, album)
        true to device.albums.album(profile, album)?.let {
            AlbumContent(collection, it, device.photos.months(collection), device.photos.canAdd(collection),
                device.albums.isPreviewsInAdvance(album))
        }
    }
    val (loaded, current) = state
    LaunchedEffect(loaded, current == null) { if (loaded && current == null) onBack() }
    var selection by remember { mutableStateOf(setOf<PhotoHash>()) }
    val grid = rememberLazyGridState()
    var menu by remember { mutableStateOf(false) }
    var dialog by rememberSaveable { mutableStateOf("") }
    val available = current?.info?.state() == State.AVAILABLE
    BackHandler(selection.isNotEmpty()) { selection = emptySet() }
    DetailScreen(current?.info?.label().orEmpty(), onBack, actions = {
        if (current != null)
            Box {
                ActionIcon(R.drawable.ic_more, stringResource(R.string.album_options), { menu = true })
                DropdownMenu(menu, { menu = false }) {
                    if (current.canAdd)
                        DropdownMenuItem({ Text(stringResource(R.string.recycle_bin)) },
                            { menu = false; navigation.navigate("recycleBin?album=${album.hex()}") })
                    DropdownMenuItem({ Text(stringResource(R.string.rename)) }, { menu = false; dialog = "rename" })
                    DropdownMenuItem({ Text(stringResource(R.string.remove_album)) }, { menu = false; dialog = "remove" })
                }
            }
    }) { padding ->
        if (current == null)
            return@DetailScreen
        // others could have been deleted by somebody else
        val selected = remember(current, selection) {
            if (selection.isEmpty()) selection else current.timeline.photos().map { it.original() }.filter { it in selection }.toSet()
        }
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (selected.isNotEmpty())
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text(pluralStringResource(R.plurals.photos_selected, selected.size, selected.size))
                    FlowRowButtons {
                        Button(onClick = {
                            saveToLibrary(ui, profile, album, selected.toList())
                            selection = emptySet()
                        }) { Text(stringResource(R.string.save_to_my_photos)) }
                        OutlinedButton(onClick = {
                            saveToGallery(ui, current.collection, selected)
                            selection = emptySet()
                        }) { Text(stringResource(R.string.save_to_gallery)) }
                        if (current.canAdd)
                            OutlinedButton(onClick = { dialog = "delete" }) { Text(stringResource(R.string.delete)) }
                        TextButton(onClick = { selection = emptySet() }) { Text(stringResource(R.string.cancel)) }
                    }
                }
            MonthGrid(current.timeline, grid, Modifier.weight(1f).fillMaxWidth(), {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    problem(current.info.state())?.let { Text(stringResource(it)) }
                    if (current.info.state() == State.REPLACEABLE)
                        OutlinedButton(onClick = { dialog = "replace" }) { Text(stringResource(R.string.replace_album)) }
                    if (available) {
                        Muted(summary(current.album))
                        FlowRowButtons {
                            if (current.canAdd)
                                OutlinedButton(onClick = { navigation.navigate("addPhotos?album=${album.hex()}") }) {
                                    Text(stringResource(R.string.add_photos))
                                }
                            OutlinedButton(onClick = { navigation.navigate("albumMembers/${album.hex()}") }) {
                                Text(stringResource(R.string.members))
                            }
                        }
                        SettingSwitch(stringResource(R.string.album_previews), current.previews) {
                            ui.run(R.string.action_failed) { ui.device.albums.setPreviewsInAdvance(album, it) }
                        }
                        if (current.timeline.photos().isEmpty())
                            Muted(stringResource(R.string.album_empty))
                    }
                }
            }) { photo ->
                val isSelected = photo.original() in selected
                fun toggle() {
                    selection = if (isSelected) selected - photo.original() else selected + photo.original()
                }
                Box {
                    Thumbnail(thumbnail(cache, current.collection, photo.original()),
                        stringResource(R.string.photo_of, dateTime(context, photo.time())), Modifier.testTag("photo")
                            .semantics { this.selected = isSelected }
                            .combinedClickable(onLongClickLabel = stringResource(R.string.select), onLongClick = ::toggle) {
                                if (selected.isEmpty())
                                    navigation.navigate("photo/${photo.original()}?album=${album.hex()}")
                                else toggle()
                            })
                    if (selected.isNotEmpty())
                        Checkbox(isSelected, null, Modifier.align(Alignment.TopEnd).padding(4.dp))
                }
            }
        }
        val close = { dialog = "" }
        when (dialog) {
            "rename" -> NameDialog(stringResource(R.string.rename), current.info.label(), close) {
                ui.run(R.string.rename_failed) { ui.device.albums.setLabel(profile, album, it) }
            }
            "remove" -> RemoveAlbumDialog(profile, current.info, close)
            "replace" -> ConfirmDialog(stringResource(R.string.replace_album), stringResource(R.string.replace_album_text),
                stringResource(R.string.replace_album), close) {
                ui.run(R.string.action_failed) { ui.device.albums.replaceCopy(album) }
            }
            "delete" -> DeleteFromAlbumDialog(current.collection, selected, close) { selection = emptySet() }
        }
    }
}

/** Offers to save the photos which are not in the library. */
@Composable
private fun RemoveAlbumDialog(profile: ProfileId, album: SharedUnitInfo, onDismiss: () -> Unit) {
    val ui = LocalUi.current
    SaveFirstDialog(profile, album.id(), { ui.device.albums.notInLibrary(profile, album.id()) },
        stringResource(R.string.remove_album_title, album.label()), stringResource(R.string.remove_album_text),
        R.plurals.remove_album_not_saved, stringResource(R.string.remove_album), onDismiss) {
        ui.run(R.string.remove_failed) { ui.device.albums.remove(profile, album.id()) }
    }
}

/** Offers to save the photos only the devices of the member have. */
@Composable
fun RemoveAlbumMemberDialog(profile: ProfileId, album: FullGuid, member: ProfileId, name: String, onDismiss: () -> Unit,
    onRemove: () -> Unit) {
    val ui = LocalUi.current
    SaveFirstDialog(profile, album, { ui.device.albums.onlyFromMember(profile, album, member) },
        stringResource(R.string.remove_album_member_title, name), stringResource(R.string.remove_album_member_text),
        R.plurals.remove_album_member_photos, stringResource(R.string.remove), onDismiss, onRemove)
}

/**
 * Confirms a removal after which photos are not available anymore, and offers to save them to the
 * library first. Asks again if this is not possible for all of them. Saving ends if the user leaves
 * the screen, and nothing is removed then.
 *
 * @param find determines the photos, runs in the background
 * @param warning contains the number of photos
 */
@Composable
private fun SaveFirstDialog(profile: ProfileId, album: FullGuid, find: () -> List<PhotoHash>, title: String, text: String,
    @PluralsRes warning: Int, remove: String, onDismiss: () -> Unit, onRemove: () -> Unit) {
    val ui = LocalUi.current
    val loaded by produceState<List<PhotoHash>?>(null) {
        value = withContext(Dispatchers.IO) {
            try {
                find()
            } catch (e: DeviceHaltedException) {
                null
            }
        }
    }
    val cancelled = remember { AtomicBoolean() }
    DisposableEffect(Unit) { onDispose { cancelled.set(true) } }
    var saving by remember { mutableStateOf(false) }
    // what could not be saved
    var problem by remember { mutableStateOf<String?>(null) }
    val photos = loaded ?: return
    fun save() {
        saving = true
        var result: SaveResult? = null
        ui.run(R.string.saving_failed, onSuccess = {
            if (!cancelled.get()) {
                if (result?.complete == true) {
                    onDismiss()
                    onRemove()
                } else
                    problem = result?.text
            }
        }) {
            try {
                result = saveToLibrary(ui, profile, album, photos) { cancelled.get() }
            } finally {
                saving = false
            }
        }
    }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) },
        text = {
            Text(if (saving) stringResource(R.string.saving_to_my_photos)
                else problem ?: (text + if (photos.isEmpty()) "" else "\n\n" +
                    pluralStringResource(warning, photos.size, photos.size)))
        },
        confirmButton = {
            if (!saving) {
                if (photos.isNotEmpty() && problem == null)
                    TextButton(onClick = ::save) { Text(stringResource(R.string.save_and_remove)) }
                TextButton(onClick = { onDismiss(); onRemove() }) {
                    Text(if (problem == null) remove else stringResource(R.string.remove_anyway))
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } })
}

/** Only deletes those the profile is permitted to. */
@Composable
fun DeleteFromAlbumDialog(album: PhotoCollection, photos: Set<PhotoHash>, onDismiss: () -> Unit, onDeleted: () -> Unit) {
    val ui = LocalUi.current
    ConfirmDialog(pluralStringResource(R.plurals.delete_from_album_title, photos.size, photos.size),
        stringResource(R.string.delete_from_album_text), stringResource(R.string.delete), onDismiss) {
        ui.run(R.string.action_failed, onSuccess = onDeleted) {
            val permitted = photos.filter { ui.device.photos.mayModify(album, it) }
            if (permitted.isEmpty())
                ui.message(ui.text(R.string.nothing_to_delete))
            else
                ui.device.photos.delete(album, permitted)
        }
    }
}

/**
 * @param complete whether all photos are in the library
 * @param text describes the result
 */
private class SaveResult(val complete: Boolean, val text: String)

/** Copies photos of an album to the library. Must not be called on the main thread. */
private fun saveToLibrary(ui: Ui, profile: ProfileId, album: FullGuid, photos: List<PhotoHash>,
    isCancelled: () -> Boolean): SaveResult {
    val results = ui.device.albums.saveToLibrary(profile, album, photos, object : AddObserver {
        override fun progress(added: Int, waiting: Boolean) = Unit
        override fun isCancelled() = isCancelled()
    })
    val saved = results.count { it == AddResult.ADDED || it == AddResult.PRESENT }
    val noSpace = results.count { it == AddResult.NO_SPACE }
    val lost = results.count { it == AddResult.UNAVAILABLE }
    val failed = photos.size - saved - noSpace - lost
    fun text(id: Int, count: Int) =
        if (count == 0) null else ui.app.resources.getQuantityString(id, count, count)
    return SaveResult(saved == photos.size, listOfNotNull(text(R.plurals.saved_to_my_photos, saved),
        text(R.plurals.photos_no_space, noSpace), text(R.plurals.album_photos_not_saved, failed),
        text(R.plurals.album_photos_lost, lost)).joinToString(" "))
}

/** Copies photos of an album to the library. Continues if the user leaves the screen. */
fun saveToLibrary(ui: Ui, profile: ProfileId, album: FullGuid, photos: List<PhotoHash>) {
    ui.message(ui.text(R.string.saving_to_my_photos))
    ui.run(R.string.saving_failed) { ui.message(saveToLibrary(ui, profile, album, photos) { false }.text) }
}

// ----------------------------------------------------------------------
// Adding
// ----------------------------------------------------------------------

/** The albums photos can be added to, `null` while loading. */
@Composable
private fun targets(profile: ProfileId): List<SharedUnitInfo>? {
    val result by deviceValue<List<SharedUnitInfo>?>(initial = null) {
        device.albums.list(profile).filter { device.photos.canAdd(PhotoCollection.album(profile, it.id())) }
    }
    return result
}

/** @param onChosen receives the id and the name of an existing or new album */
@Composable
private fun AlbumChoice(profile: ProfileId, onChosen: (FullGuid, String) -> Unit) {
    val ui = LocalUi.current
    val albums = targets(profile) ?: return
    var creating by rememberSaveable { mutableStateOf(false) }
    LazyColumn {
        item { Muted(stringResource(R.string.add_to_album_help), Modifier.padding(bottom = 8.dp)) }
        items(albums, key = { it.id().hex() }) { album ->
            ListItem({ Text(album.label(), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                Modifier.clickable { onChosen(album.id(), album.label()) }.testTag("targetAlbum"))
        }
        item { OutlinedButton(onClick = { creating = true }) { Text(stringResource(R.string.new_album)) } }
    }
    if (creating)
        NameDialog(stringResource(R.string.new_album), "", { creating = false }) { name ->
            var id: FullGuid? = null
            ui.run(R.string.create_album_failed, { onChosen(id!!, name) }) { id = ui.device.albums.create(profile, name) }
        }
}

@Composable
fun AddToAlbumDialog(profile: ProfileId, count: Int, onDismiss: () -> Unit, onChosen: (FullGuid, String) -> Unit) =
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text(pluralStringResource(R.plurals.add_to_album_title, count, count)) },
        text = { AlbumChoice(profile) { id, label -> onDismiss(); onChosen(id, label) } },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } })

/** Adds photos of the library. */
fun addToAlbum(ui: Ui, profile: ProfileId, album: FullGuid, label: String, photos: List<PhotoHash>) =
    ui.run(R.string.add_photos_failed, { ui.message(ui.text(R.string.added_to_album, label)) }) {
        ui.device.albums.addFromLibrary(profile, album, photos)
    }

/** Chooses the album for photos shared by another app. */
@Composable
fun AddSharedToAlbumScreen(files: List<Uri>, navigation: NavController, onHandled: () -> Unit) {
    val ui = LocalUi.current
    val profile = remember { ui.currentProfile() } ?: return
    val close = { onHandled(); navigation.popBackStack(); Unit }
    DetailScreen(stringResource(R.string.add_to_album), close) { padding ->
        // the access to the files is lost when the app is restarted
        LaunchedEffect(files) { if (files.isEmpty()) close() }
        Column(Modifier.padding(padding).fillMaxSize().padding(16.dp)) {
            AlbumChoice(profile) { album, _ ->
                addSharedPhotos(ui, PhotoCollection.album(profile, album), files)
                close()
                navigation.navigate("album/${album.hex()}")
            }
        }
    }
}

/** A file of another app. */
private class SharedPhotoFile(private val ui: Ui, private val uri: Uri, private val name: String, private val size: Long,
    private val time: Long) : PhotoFile {
    override fun name() = name

    override fun size() = size

    override fun modifiedAt() = time

    /** Including the location, if this is permitted. */
    private fun original(): InputStream? = try {
        if (uri.authority == MediaStore.AUTHORITY && ui.phone.gallery.isPermitted())
            ui.app.contentResolver.openInputStream(MediaStore.setRequireOriginal(uri))
        else null
    } catch (e: UnsupportedOperationException) {
        null
    } catch (e: SecurityException) {
        null
    }

    override fun open(): InputStream = try {
        original() ?: ui.app.contentResolver.openInputStream(uri)
    } catch (e: SecurityException) {
        throw IOException(e)
    } ?: throw IOException(ui.text(R.string.file_unavailable))
}

private fun addSharedPhotos(ui: Ui, album: PhotoCollection, uris: List<Uri>) {
    ui.message(ui.text(R.string.adding_photos))
    ui.run(R.string.add_photos_failed) { addPhotos(ui, album, uris.map { sharedFile(ui, it) }) }
}

internal fun sharedFile(ui: Ui, uri: Uri): PhotoFile {
    var name = uri.lastPathSegment?.substringAfterLast('/') ?: "photo"
    var size = 0L
    // used if the file does not contain when the photo was taken
    var time = System.currentTimeMillis()
    // other apps can offer any columns
    ui.app.contentResolver.query(uri, null, null, null, null)?.use {
        if (it.moveToFirst()) {
            fun column(id: String) = it.getColumnIndex(id).takeIf { index -> index >= 0 && !it.isNull(index) }
            column(OpenableColumns.DISPLAY_NAME)?.let { index -> name = it.getString(index) }
            column(OpenableColumns.SIZE)?.let { index -> size = it.getLong(index) }
            column(MediaStore.MediaColumns.DATE_MODIFIED)?.let { index -> time = it.getLong(index) * 1000 }
        }
    }
    return SharedPhotoFile(ui, uri, name, size, time)
}
