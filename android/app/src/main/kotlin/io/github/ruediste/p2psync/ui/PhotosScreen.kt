package io.github.ruediste.p2psync.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.navigation.NavController
import com.github.ruediste.p2psync.device.DeviceBlockedException
import com.github.ruediste.p2psync.identity.FullGuid
import com.github.ruediste.p2psync.identity.ProfileId
import com.github.ruediste.p2psync.photo.PhotoCollection
import com.github.ruediste.p2psync.photo.PhotoEntry
import com.github.ruediste.p2psync.photo.PhotoHash
import com.github.ruediste.p2psync.photo.PhotoOriginalsService.Removal
import com.github.ruediste.p2psync.photo.PhotoService.AddResult
import com.github.ruediste.p2psync.photo.PhotoService.LibraryInfo
import com.github.ruediste.p2psync.photo.PhotoService.PhotoFile
import com.github.ruediste.p2psync.photo.PhotoService.State
import com.github.ruediste.p2psync.photo.PhotoStore
import com.github.ruediste.p2psync.profile.PersonNames
import com.github.ruediste.p2psync.profile.PersonNames.PersonName
import io.github.ruediste.p2psync.R
import io.github.ruediste.p2psync.platform.Gallery
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

val CELL_SIZE = 110.dp
private const val THUMBNAIL_CACHE_BYTES = 32 * 1024 * 1024

private class PhotoList(val profile: ProfileId, val info: LibraryInfo, val photos: List<PhotoStore.Position>) {
    val library = PhotoCollection.library(profile)!!
}

/** The library of the current profile, or its albums. */
@Composable
fun PhotosScreen(padding: PaddingValues, navigation: NavController) {
    var albums by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.padding(padding).fillMaxSize()) {
        Row(Modifier.padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp)) {
            FilterChip(!albums, { albums = false }, { Text(stringResource(R.string.all_photos)) })
            FilterChip(albums, { albums = true }, { Text(stringResource(R.string.albums)) }, Modifier.testTag("albums"))
        }
        if (albums) AlbumList(navigation) else Library(navigation)
    }
}

/** `null` while loading, and if there is no image. */
@Composable
private fun loadedImage(vararg keys: Any?, load: () -> Bitmap?): Bitmap? {
    val image by produceState<Bitmap?>(null, *keys) {
        value = withContext(Dispatchers.IO) {
            try {
                load()
            } catch (e: DeviceBlockedException) {
                null
            } catch (e: IOException) {
                null // deleted in the meantime
            }
        }
    }
    return image
}

@Composable
fun rememberCache() = remember {
    object : LruCache<Any, Bitmap>(THUMBNAIL_CACHE_BYTES) {
        override fun sizeOf(key: Any, value: Bitmap) = value.allocationByteCount
    }
}

@Composable
fun thumbnail(cache: LruCache<Any, Bitmap>, collection: PhotoCollection, photo: PhotoHash): Bitmap? {
    val ui = LocalUi.current
    return cache[photo] ?: loadedImage(photo) {
        ui.device.photos.thumbnail(collection, photo)?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
            ?.also { cache.put(photo, it) }
    }
}

@Composable
fun Badge(text: String, modifier: Modifier) =
    Text(text, modifier.padding(4.dp).background(MaterialTheme.colorScheme.inverseSurface, CircleShape)
        .padding(horizontal = 7.dp), MaterialTheme.colorScheme.inverseOnSurface, style = MaterialTheme.typography.labelLarge)

@Composable
fun Thumbnail(image: Bitmap?, description: String, modifier: Modifier) =
    Box(modifier.aspectRatio(1f).background(MaterialTheme.colorScheme.surfaceContainer)
        .semantics { contentDescription = description }) {
        if (image != null)
            Image(image.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }

/** The library of the current profile. Pressing a photo for some time starts selecting several of them. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Library(navigation: NavController) {
    val ui = LocalUi.current
    val context = LocalContext.current
    val cache = rememberCache()
    var replacing by rememberSaveable { mutableStateOf(false) }
    val state by deviceValue<PhotoList?>(initial = null) {
        currentProfile()?.let { PhotoList(it, device.photos.info(it), device.photos.timeline(it)) }
    }
    // takes longer than the list
    val backup by deviceValue<PhotoBackupState?>(initial = null) { readPhotoBackup(this) }
    val originals by deviceValue<Pair<Removal, Boolean>?>(initial = null) {
        val profile = currentProfile() ?: return@deviceValue null
        val settings = device.photos.settings(profile)
        if (!settings.backup()) null
        else readRemoval(this, profile, settings.originals())?.let { it to settings.originals().remove() }
    }
    val galleryRemoval = rememberGalleryRemoval()
    var selection by remember { mutableStateOf(setOf<PhotoHash>()) }
    var deleting by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    BackHandler(selection.isNotEmpty()) { selection = emptySet() }
    val current = state ?: return
    // others could have been deleted on another device
    val selected = remember(current, selection) {
        if (selection.isEmpty()) selection else current.photos.map { it.original() }.filter { it in selection }.toSet()
    }
    Column(Modifier.fillMaxSize()) {
        if (selected.isNotEmpty())
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(pluralStringResource(R.plurals.photos_selected, selected.size, selected.size))
                FlowRowButtons {
                    Button(onClick = { adding = true }) { Text(stringResource(R.string.add_to_album)) }
                    OutlinedButton(onClick = {
                        saveToGallery(ui, current.library, selected)
                        selection = emptySet()
                    }) { Text(stringResource(R.string.save_to_gallery)) }
                    if (current.info.state() == State.AVAILABLE)
                        OutlinedButton(onClick = { deleting = true }) { Text(stringResource(R.string.delete_photos_everywhere)) }
                    TextButton(onClick = { selection = emptySet() }) { Text(stringResource(R.string.cancel)) }
                }
            }
        GalleryRemovalProgress(galleryRemoval)
        LazyVerticalGrid(GridCells.Adaptive(CELL_SIZE), Modifier.weight(1f).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    when (current.info.state()!!) {
                        State.AVAILABLE -> {
                            Muted(stringResource(R.string.photos_help))
                            originals?.let { (removal, offer) ->
                                OriginalsStatus(current.profile, removal, offer, galleryRemoval) { navigation.navigate("freeUpSpace") }
                            }
                            backup?.let { PhotoBackupStatus(it, navigation) }
                        }
                        State.JOINING -> Muted(stringResource(R.string.photos_joining))
                        State.LEAVING -> Muted(stringResource(R.string.photos_leaving))
                        State.EXCLUDED -> Text(stringResource(R.string.photos_excluded))
                        State.REPLACEABLE -> {
                            Text(stringResource(R.string.photos_replaceable, onlyHere(ui, current)))
                            Button(onClick = {
                                ui.run(R.string.action_failed) {
                                    saveToGallery(ui, current.library, ui.device.photos.onlyHere(current.profile))
                                }
                            }) { Text(stringResource(R.string.save_to_gallery)) }
                            OutlinedButton(onClick = { replacing = true }) { Text(stringResource(R.string.replace_photos)) }
                        }
                    }
                }
            }
            items(current.photos, key = { it.original().toString() }) { photo ->
                val image = thumbnail(cache, current.library, photo.original())
                val badge = backup?.overview?.let {
                    when (photo.original()) {
                        in it.notBackedUp -> "↑" to R.string.photo_not_backed_up
                        in it.onlyOther -> "1" to R.string.photo_one_copy
                        else -> null
                    }
                }
                val description = stringResource(R.string.photo_of, dateTime(context, photo.time())) +
                        badge?.let { ", " + stringResource(it.second) }.orEmpty()
                val isSelected = photo.original() in selected
                fun toggle() {
                    selection = if (isSelected) selected - photo.original() else selected + photo.original()
                }
                Box {
                    Thumbnail(image, description, Modifier.testTag("photo")
                        .semantics { this.selected = isSelected }
                        .combinedClickable(onLongClickLabel = stringResource(R.string.select), onLongClick = ::toggle) {
                            if (selected.isEmpty()) navigation.navigate("photo/${photo.original()}") else toggle()
                        })
                    if (selected.isNotEmpty())
                        Checkbox(isSelected, null, Modifier.align(Alignment.TopEnd).padding(4.dp))
                    if (badge != null)
                        Badge(badge.first, Modifier.align(Alignment.BottomEnd))
                }
            }
        }
    }
    if (deleting)
        DeleteEverywhereDialog(current.profile, selected, galleryRemoval, { deleting = false }) { selection = emptySet() }
    if (adding)
        AddToAlbumDialog(current.profile, selected.size, { adding = false }) { album, label ->
            addToAlbum(ui, current.profile, album, label, selected.toList())
            selection = emptySet()
        }
    if (replacing)
        ConfirmDialog(stringResource(R.string.replace_photos_title),
            stringResource(R.string.replace_photos_text, onlyHere(ui, current)),
            stringResource(R.string.replace_photos), { replacing = false }) {
            ui.run(R.string.action_failed) { ui.device.photos.replaceLibrary(current.profile) }
        }
}

private fun onlyHere(ui: Ui, list: PhotoList) = list.info.onlyHere()
    .let { ui.app.resources.getQuantityString(R.plurals.photos_only_here, it, it) }

/** Who added a photo to an album, and what the current profile can do with it. */
private class AddedBy(val person: PersonName, val mayDelete: Boolean, val canBeSupplied: Boolean)

/** A single photo. The thumbnail is shown until the preview is available. */
@Composable
fun PhotoScreen(original: PhotoHash, album: FullGuid?, onBack: () -> Unit) {
    val ui = LocalUi.current
    val context = LocalContext.current
    val profile = remember { ui.currentProfile() } ?: return
    val collection = PhotoCollection(profile, album)
    var attempt by rememberSaveable { mutableIntStateOf(0) }
    val photo by produceState<PhotoEntry?>(null) {
        value = withContext(Dispatchers.IO) { ui.device.photos.get(collection, original) }
    }
    val thumbnail = loadedImage(original) {
        ui.device.photos.thumbnail(collection, original)?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
    }
    // false while loading
    val preview by produceState<Pair<Boolean, Bitmap?>>(false to null, photo, attempt) {
        val entry = photo ?: return@produceState
        value = false to null
        value = true to withContext(Dispatchers.IO) {
            try {
                ui.device.photos.displayPreview(collection, entry)?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
            } catch (e: DeviceBlockedException) {
                null
            }
        }
    }
    val added by produceState<AddedBy?>(null, photo, attempt) {
        val entry = photo
        if (album != null && entry != null)
            value = withContext(Dispatchers.IO) {
                try {
                    AddedBy(ui.read(profile) { PersonNames(it).get(entry.addedBy()) },
                        ui.device.photos.mayModify(collection, original),
                        ui.device.photos.canBeSupplied(collection, original))
                } catch (e: DeviceBlockedException) {
                    null
                }
            }
    }
    var deleting by rememberSaveable { mutableStateOf(false) }
    DetailScreen(photo?.let { dateTime(context, it.takenAt()) }.orEmpty(), onBack) { padding ->
        if (deleting && album != null)
            DeleteFromAlbumDialog(collection, setOf(original), { deleting = false }, onBack)
        else if (deleting)
            // the original is removed by the page "Photos", as this one is closed
            DeleteEverywhereDialog(profile, setOf(original), null, { deleting = false }, onBack)
        Column(Modifier.padding(padding).fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black), Alignment.Center) {
                (preview.second ?: thumbnail)?.let {
                    Image(it.asImageBitmap(), photo?.name(), Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                }
                if (!preview.first)
                    CircularProgressIndicator()
            }
            if (preview.first && preview.second == null)
                Column(Modifier.padding(16.dp)) {
                    val person = added?.person
                    Muted(if (added?.canBeSupplied == false)
                        stringResource(R.string.photo_lost)
                    else if (person == null || person.kind() == PersonNames.Kind.MYSELF)
                        stringResource(R.string.photo_not_available)
                    else stringResource(R.string.photo_of_other_not_available, person.name()))
                    TextButton(onClick = { attempt++ }) { Text(stringResource(R.string.try_again)) }
                }
            added?.person?.let {
                Muted(stringResource(R.string.added_by, ui.describe(it)), Modifier.padding(16.dp, 8.dp))
            }
            if (photo != null)
                Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    FlowRowButtons {
                        if (album != null)
                            Button(onClick = { saveToLibrary(ui, profile, album, listOf(original)) }) {
                                Text(stringResource(R.string.save_to_my_photos))
                            }
                        OutlinedButton(onClick = { saveToGallery(ui, collection, listOf(original)) }) {
                            Text(stringResource(R.string.save_to_gallery))
                        }
                        if (album == null)
                            OutlinedButton(onClick = { deleting = true }) { Text(stringResource(R.string.delete_photos_everywhere)) }
                        else if (added?.mayDelete == true)
                            OutlinedButton(onClick = { deleting = true }) { Text(stringResource(R.string.delete)) }
                    }
                }
        }
    }
}

private const val MAX_GALLERY_ITEMS = 2000

/** Selects photos of the gallery, and copies them to the library or an album. */
@Composable
fun AddPhotosScreen(album: FullGuid?, onBack: () -> Unit) {
    val ui = LocalUi.current
    val context = LocalContext.current
    val cache = rememberCache()
    val profile = remember { ui.currentProfile() } ?: return
    var permitted by remember { mutableStateOf(ui.phone.gallery.isPermitted()) }
    // could have been changed in the settings
    LifecycleEventEffect(Lifecycle.Event.ON_START) { permitted = ui.phone.gallery.isPermitted() }
    val photos by produceState<List<Gallery.Item>?>(null, permitted) {
        value = if (permitted) withContext(Dispatchers.IO) { ui.phone.gallery.list(MAX_GALLERY_ITEMS) } else null
    }
    var selected by remember { mutableStateOf(setOf<Gallery.Item>()) }
    DetailScreen(stringResource(R.string.add_photos), onBack, actions = {
        if (permitted)
            TextButton(enabled = selected.isNotEmpty(), onClick = {
                addPhotos(ui, PhotoCollection(profile, album),
                    photos.orEmpty().filter { it in selected }.map { ui.phone.gallery.file(it) })
                onBack()
            }) { Text(stringResource(R.string.add_count, selected.size)) }
    }) { padding ->
        val items = photos
        if (!permitted)
            ScrollColumn(padding) {
                PhotoPermission { permitted = ui.phone.gallery.isPermitted() }
            }
        else if (items == null)
            Box(Modifier.padding(padding).fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
        else if (items.isEmpty())
            EmptyState(stringResource(R.string.gallery_empty), Modifier.padding(padding))
        else
            LazyVerticalGrid(GridCells.Adaptive(CELL_SIZE), Modifier.padding(padding).fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                items(items, key = { it.uri.toString() }) { item ->
                    val image = cache[item.uri] ?: loadedImage(item.uri) {
                        context.contentResolver.loadThumbnail(item.uri, Size(320, 320), null).also { cache.put(item.uri, it) }
                    }
                    Box(Modifier.toggleable(item in selected, role = Role.Checkbox) {
                        selected = if (it) selected + item else selected - item
                    }) {
                        Thumbnail(image, stringResource(if (item.video) R.string.video_of else R.string.photo_of,
                            dateTime(context, item.time)), Modifier.testTag("galleryItem"))
                        Checkbox(item in selected, null, Modifier.align(Alignment.TopEnd).padding(4.dp))
                    }
                }
            }
    }
}

fun openAppSettings(context: android.content.Context) = context.startActivity(
    android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        android.net.Uri.fromParts("package", context.packageName, null)))

fun addPhotos(ui: Ui, collection: PhotoCollection, files: List<PhotoFile>) {
    ui.message(ui.text(R.string.adding_photos))
    ui.run(R.string.add_photos_failed) {
        val results = ui.device.photos.add(collection, files)
        val lines = AddResult.entries.mapNotNull { result ->
            val count = results.count { it == result }
            val text = when (result) {
                AddResult.ADDED -> R.plurals.photos_added
                AddResult.PRESENT -> R.plurals.photos_present
                AddResult.UNSUPPORTED -> R.plurals.photos_unsupported
                AddResult.UNREADABLE, AddResult.FAILED, AddResult.UNAVAILABLE, AddResult.MISSING_LIBRARY -> R.plurals.photos_unreadable
                AddResult.POSTPONED -> R.plurals.photos_postponed
                AddResult.NO_SPACE -> R.plurals.photos_no_space
            }
            if (count == 0) null else ui.app.resources.getQuantityString(text, count, count)
        }
        ui.message(lines.joinToString(" "))
    }
}
