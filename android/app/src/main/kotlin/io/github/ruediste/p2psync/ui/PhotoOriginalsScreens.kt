package io.github.ruediste.p2psync.ui

import android.app.Activity
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.github.ruediste.p2psync.device.DeviceHaltedException
import com.github.ruediste.p2psync.identity.FullGuid
import com.github.ruediste.p2psync.identity.ProfileId
import com.github.ruediste.p2psync.photo.PhotoAlbumService.Containing
import com.github.ruediste.p2psync.photo.PhotoCollection
import com.github.ruediste.p2psync.photo.PhotoHash
import com.github.ruediste.p2psync.photo.PhotoKeep
import com.github.ruediste.p2psync.photo.PhotoOriginalsService.Original
import com.github.ruediste.p2psync.photo.PhotoOriginalsService.Removal
import com.github.ruediste.p2psync.photo.PhotoService.DeletedPhoto
import com.github.ruediste.p2psync.photo.PhotoSettings
import com.github.ruediste.p2psync.photo.PhotoSettings.Originals
import com.github.ruediste.p2psync.photo.PhotoTransferService.TransferObserver
import io.github.ruediste.p2psync.R
import io.github.ruediste.p2psync.platform.Gallery
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** How many files are compared before the progress is updated. */
private const val VERIFIED_FILES = 20

// ----------------------------------------------------------------------
// Removing originals
// ----------------------------------------------------------------------

/** Removes files from the gallery, while the screen is shown. Android asks the user for each part. */
@Stable
class GalleryRemoval(private val ui: Ui, private val scope: CoroutineScope) {
    /** The compared files and their total number. `null` while nothing is being removed. */
    var progress by mutableStateOf<Pair<Int, Int>?>(null)
        private set
    internal var launch: (IntentSenderRequest) -> Unit = {}
    private var answer: CompletableDeferred<Boolean>? = null

    internal fun answered(allowed: Boolean) {
        answer?.complete(allowed)
    }

    fun start(profile: ProfileId, originals: List<Original>) {
        if (progress != null || originals.isEmpty())
            return
        progress = 0 to originals.size
        scope.launch {
            var removed = 0
            var changed = 0
            try {
                for (part in originals.chunked(Gallery.MAX_DELETED_FILES)) {
                    val verified = mutableListOf<Original>()
                    for (files in part.chunked(VERIFIED_FILES)) {
                        verified += withContext(Dispatchers.IO) {
                            ui.device.photoOriginals.verify(profile, files) { !isActive }
                        }
                        progress = progress?.let { it.first + files.size to it.second }
                    }
                    changed += part.size - verified.size
                    if (verified.isEmpty())
                        continue
                    val request = withContext(Dispatchers.IO) { ui.phone.gallery.deleteRequest(verified.map { it.file() }) }
                    val current = CompletableDeferred<Boolean>().also { answer = it }
                    launch(IntentSenderRequest.Builder(request).build())
                    if (!current.await())
                        break
                    removed += verified.size
                }
                if (changed > 0)
                    ui.message(ui.app.resources.getQuantityString(R.plurals.originals_changed, changed, changed))
                else if (removed > 0)
                    ui.message(ui.app.resources.getQuantityString(R.plurals.originals_removed, removed, removed))
            } catch (e: CancellationException) {
                throw e
            } catch (e: DeviceHaltedException) {
                // the user has to restart the app
            } catch (e: Exception) {
                ui.message(ui.text(R.string.action_failed) + ": " + (e.message ?: e.toString()))
            } finally {
                progress = null
                ui.phone.photoBackup.scan()
            }
        }
    }
}

@Composable
fun rememberGalleryRemoval(): GalleryRemoval {
    val ui = LocalUi.current
    val scope = rememberCoroutineScope()
    val removal = remember(ui, scope) { GalleryRemoval(ui, scope) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        removal.answered(it.resultCode == Activity.RESULT_OK)
    }
    removal.launch = launcher::launch
    return removal
}

@Composable
fun GalleryRemovalProgress(removal: GalleryRemoval) = removal.progress?.let { (compared, count) ->
    Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
        Muted(stringResource(R.string.comparing_originals))
        LinearProgressIndicator({ compared.toFloat() / count }, Modifier.fillMaxWidth())
    }
}

/** `null` if the library is not available, or the gallery cannot be read. */
fun readRemoval(ui: Ui, profile: ProfileId, keep: Originals? = null): Removal? = try {
    if (ui.phone.gallery.isPermitted)
        ui.device.photoOriginals.removable(profile, ui.phone.gallery, keep ?: ui.device.photos.settings(profile).originals())
    else null
} catch (e: IOException) {
    null
}

/** What can be removed from the gallery at the moment. Only shown if there is something. */
@Composable
fun OriginalsStatus(profile: ProfileId, removal: Removal, offerOriginals: Boolean, galleryRemoval: GalleryRemoval,
    navigate: () -> Unit) {
    val deleted = removal.deleted().size
    if (deleted > 0) {
        Text(pluralStringResource(R.plurals.deleted_in_gallery, deleted, deleted))
        OutlinedButton(enabled = galleryRemoval.progress == null, onClick = { galleryRemoval.start(profile, removal.deleted()) },
            modifier = Modifier.testTag("removeDeleted")) { Text(stringResource(R.string.remove_from_gallery)) }
    }
    val originals = removal.originals().size
    if (offerOriginals && originals > 0)
        Button(onClick = navigate, modifier = Modifier.testTag("openFreeUpSpace")) {
            Text(pluralStringResource(R.plurals.remove_originals, originals, originals))
        }
}

private val RECENT_DAYS = listOf(0 to R.string.keep_no_recent, 30 to R.string.keep_30_days, 180 to R.string.keep_6_months,
    365 to R.string.keep_a_year)

/** Removes the files of the gallery whose photos are stored by the app. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FreeUpSpaceScreen(onBack: () -> Unit) {
    val ui = LocalUi.current
    val context = LocalContext.current
    val galleryRemoval = rememberGalleryRemoval()
    val state by deviceValue<Triple<PhotoBackupState, Removal?, Boolean>?>(initial = null) {
        readPhotoBackup(this)?.let {
            Triple(it, readRemoval(this, it.profile), device.photos.isPaused(PhotoCollection(it.profile, null)))
        }
    }
    val albums by produceState(emptyList<Gallery.Album>()) {
        value = withContext(Dispatchers.IO) {
            try {
                ui.phone.gallery.albums()
            } catch (e: IOException) {
                emptyList()
            }
        }
    }
    DetailScreen(stringResource(R.string.free_up_space), onBack) { padding ->
        ScrollColumn(padding) {
            val (backup, removal, paused) = state ?: return@ScrollColumn
            val overview = backup.overview
            val keep = overview.settings.originals()
            fun change(recentDays: Int, keepAlbums: Set<String>) = ui.run(R.string.action_failed) {
                ui.device.photos.setSettings(backup.profile) {
                    it.withOriginals(Originals(it.originals().remove(), recentDays, keepAlbums))
                }
            }
            Text(stringResource(R.string.free_up_space_help))
            Section(stringResource(R.string.keep_recent)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((days, text) in RECENT_DAYS)
                        FilterChip(keep.keepRecentDays() == days, { change(days, keep.keepAlbums()) }, { Text(stringResource(text)) })
                }
            }
            Section(stringResource(R.string.keep_albums)) {
                fun toggle(id: String, checked: Boolean) = change(keep.keepRecentDays(),
                    if (checked) keep.keepAlbums() + id else keep.keepAlbums() - id)
                CheckRow(stringResource(R.string.favorites), PhotoSettings.FAVORITES in keep.keepAlbums(), "keepFavorites") {
                    toggle(PhotoSettings.FAVORITES, it)
                }
                for (album in albums.filter { it.id in overview.settings.albums() })
                    CheckRow(album.name, album.id in keep.keepAlbums(), "keepAlbum", album.count) { toggle(album.id, it) }
            }
            if (removal == null) {
                Muted(stringResource(if (paused) R.string.update_first else R.string.gallery_not_readable))
                return@ScrollColumn
            }
            val count = removal.originals().size
            if (count == 0)
                Text(stringResource(R.string.no_originals))
            else {
                val single = removal.originals().count { it.singleCopy() }
                val converted = removal.originals().count { it.converted() }
                Text(when {
                    single == 0 -> pluralStringResource(R.plurals.originals_backed_up, count, count)
                    overview.keep == PhotoKeep.NONE -> pluralStringResource(R.plurals.originals_other_device, count, count)
                    else -> pluralStringResource(R.plurals.originals_stored, count, count)
                } + " " + stringResource(R.string.originals_bytes, size(context, removal.bytes())))
                if (converted > 0)
                    Muted(pluralStringResource(R.plurals.originals_converted, converted, converted))
                if (single > 0)
                    Text(if (overview.keep == PhotoKeep.NONE)
                        pluralStringResource(R.plurals.originals_single_other, single, single,
                            overview.onlyOtherNames.sorted().joinToString())
                    else pluralStringResource(R.plurals.originals_single_here, single, single))
                GalleryRemovalProgress(galleryRemoval)
                Button(enabled = galleryRemoval.progress == null, modifier = Modifier.testTag("removeOriginalsNow"),
                    onClick = { galleryRemoval.start(backup.profile, removal.originals()) }) {
                    Text(pluralStringResource(R.plurals.remove_originals, count, count))
                }
            }
            if (removal.notStored() > 0)
                Muted(pluralStringResource(R.plurals.originals_not_stored, removal.notStored(), removal.notStored()))
        }
    }
}

// ----------------------------------------------------------------------
// Getting photos back
// ----------------------------------------------------------------------

/** Copies the full files to the gallery. Continues if the user leaves the screen. */
fun saveToGallery(ui: Ui, collection: PhotoCollection, photos: Collection<PhotoHash>) {
    ui.message(ui.text(R.string.saving_photos))
    ui.run(R.string.saving_failed) {
        var saved = 0
        var lost = 0
        for (photo in photos) {
            val entry = ui.device.photos.get(collection, photo) ?: continue
            val complete = ui.phone.gallery.save(entry.fileName(), entry.format()) { target ->
                ui.device.photos.export(collection, entry, target, object : TransferObserver {
                    override fun isStopped() = false
                    override fun received(bytes: Long) = Unit
                })
            }
            if (complete)
                saved++
            else if (!ui.device.photos.canBeSupplied(collection, photo))
                lost++
        }
        val missing = photos.size - saved - lost
        ui.message(listOfNotNull(
            if (saved > 0 || missing + lost == 0) ui.app.resources.getQuantityString(R.plurals.photos_saved, saved, saved) else null,
            if (missing > 0) ui.app.resources.getQuantityString(R.plurals.photos_not_saved, missing, missing) else null,
            if (lost > 0) ui.app.resources.getQuantityString(R.plurals.album_photos_lost, lost, lost) else null)
            .joinToString(" "))
    }
}

// ----------------------------------------------------------------------
// Deleting everywhere
// ----------------------------------------------------------------------

/** @param removal deletes the files of the gallery too, `null` to leave this to the page "Photos" */
@Composable
fun DeleteEverywhereDialog(profile: ProfileId, photos: Set<PhotoHash>, removal: GalleryRemoval?, onDismiss: () -> Unit,
    onDeleted: () -> Unit) {
    val ui = LocalUi.current
    var fromAlbums by rememberSaveable { mutableStateOf(false) }
    // null while loading
    val albums by produceState<List<Containing>?>(null, photos) {
        value = withContext(Dispatchers.IO) {
            try {
                ui.device.albums.containing(profile, photos.toList())
            } catch (e: DeviceHaltedException) {
                null
            }
        }
    }
    val containing = albums ?: return
    val (deletable, others) = containing.partition { it.mayDelete() }
    fun names(list: List<Containing>) = list.joinToString { it.album().label() }
    ConfirmDialog(pluralStringResource(R.plurals.delete_everywhere_title, photos.size, photos.size), {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.delete_everywhere_text))
            if (deletable.isNotEmpty())
                SettingSwitch(stringResource(R.string.delete_from_albums, names(deletable)), fromAlbums) { fromAlbums = it }
            if (others.isNotEmpty())
                Text(stringResource(R.string.remains_in_albums, names(others)))
        }
    }, stringResource(R.string.delete_photos_everywhere), onDismiss) {
        var originals = emptyList<Original>()
        ui.run(R.string.action_failed, onSuccess = {
            removal?.start(profile, originals)
            onDeleted()
        }) {
            val before = readRemoval(ui, profile)?.deleted().orEmpty().map { it.file().id() }.toSet()
            if (fromAlbums)
                deletable.forEach {
                    ui.device.photos.delete(PhotoCollection.album(profile, it.album().id()), it.photos())
                }
            ui.device.photos.delete(profile, photos.toList())
            // those deleted on other devices are not mentioned here
            originals = readRemoval(ui, profile)?.deleted().orEmpty().filter { it.file().id() !in before }
        }
    }
}

/** The deleted photos of the library, or of an album. */
@Composable
fun RecycleBinScreen(album: FullGuid?, onBack: () -> Unit) {
    val ui = LocalUi.current
    val context = LocalContext.current
    val cache = rememberCache()
    var selected by remember { mutableStateOf(setOf<PhotoHash>()) }
    var purging by remember { mutableStateOf(false) }
    val state by deviceValue<Triple<PhotoCollection, List<DeletedPhoto>, Boolean>?>(initial = null) {
        currentProfile()?.let { PhotoCollection(it, album) }
            ?.let { Triple(it, device.photos.bin(it), device.photos.isPaused(it)) }
    }
    DetailScreen(stringResource(R.string.recycle_bin), onBack) { padding: PaddingValues ->
        val (collection, photos, paused) = state ?: return@DetailScreen
        if (photos.isEmpty()) {
            EmptyState(stringResource(R.string.recycle_bin_empty), Modifier.padding(padding))
            return@DetailScreen
        }
        val chosen = photos.map { it.original() }.filter { it in selected }
        Column(Modifier.padding(padding).fillMaxSize()) {
            Column(Modifier.padding(16.dp), Arrangement.spacedBy(8.dp)) {
                Muted(stringResource(if (paused) R.string.recycle_bin_paused else R.string.recycle_bin_help))
                FlowRowButtons {
                    Button(enabled = chosen.isNotEmpty(), modifier = Modifier.testTag("restorePhotos"), onClick = {
                        ui.run(R.string.action_failed) { ui.device.photos.restore(collection, chosen) }
                        selected = emptySet()
                    }) { Text(stringResource(R.string.restore)) }
                    OutlinedButton(enabled = chosen.isNotEmpty() && !paused, onClick = { purging = true }) {
                        Text(stringResource(R.string.delete_now))
                    }
                }
            }
            LazyVerticalGrid(GridCells.Adaptive(CELL_SIZE), Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                items(photos, key = { it.original().toString() }) { photo ->
                    val image: Bitmap? = thumbnail(cache, collection, photo.original())
                    val days = TimeUnit.MILLISECONDS.toDays(photo.purgeAt() - System.currentTimeMillis()).toInt()
                        .coerceAtLeast(0) + 1
                    val left = pluralStringResource(R.plurals.days_left, days, days)
                    Box(Modifier.toggleable(photo.original() in selected, role = Role.Checkbox) {
                        selected = if (it) selected + photo.original() else selected - photo.original()
                    }) {
                        Thumbnail(image, stringResource(R.string.deleted_photo, dateTime(context, photo.deletedAt()), left),
                            Modifier.testTag("deletedPhoto"))
                        Checkbox(photo.original() in selected, null, Modifier.align(Alignment.TopEnd).padding(4.dp))
                        Badge(left, Modifier.align(Alignment.BottomEnd))
                    }
                }
            }
        }
        if (purging)
            ConfirmDialog(pluralStringResource(R.plurals.purge_title, chosen.size, chosen.size),
                stringResource(R.string.purge_text), stringResource(R.string.delete_now), { purging = false }) {
                ui.run(R.string.action_failed) { ui.device.photos.purge(collection, chosen) }
                selected = emptySet()
            }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FlowRowButtons(content: @Composable () -> Unit) =
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { content() }
