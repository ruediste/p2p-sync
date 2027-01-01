package io.github.ruediste.p2psync.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.navigation.NavController
import com.github.ruediste.p2psync.identity.ProfileId
import com.github.ruediste.p2psync.photo.PhotoBackupAppCtrl.Status
import com.github.ruediste.p2psync.photo.PhotoBackupAppCtrl.Waiting
import com.github.ruediste.p2psync.photo.PhotoKeep
import com.github.ruediste.p2psync.photo.PhotoOverviewService.Failure
import com.github.ruediste.p2psync.photo.PhotoOverviewService.OtherDevice
import com.github.ruediste.p2psync.photo.PhotoOverviewService.Overview
import com.github.ruediste.p2psync.photo.PhotoPreviews
import com.github.ruediste.p2psync.photo.PhotoQuality
import com.github.ruediste.p2psync.photo.PhotoSettings.Originals
import com.github.ruediste.p2psync.photo.PhotoSyncUnit.Remaining
import io.github.ruediste.p2psync.R
import io.github.ruediste.p2psync.platform.Gallery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

/** The library of the current profile, and the backup of this phone. */
class PhotoBackupState(val profile: ProfileId, val overview: Overview, val status: Status?,
    val notReached: List<OtherDevice>, val access: Gallery.Access)

/** `null` if the library is not available. */
fun readPhotoBackup(ui: Ui): PhotoBackupState? {
    val profile = ui.currentProfile() ?: return null
    val overview = ui.device.photoOverview.overview(profile) ?: return null
    return PhotoBackupState(profile, overview, ui.phone.photoBackup.status(profile),
        ui.device.photoOverview.notReached(overview), ui.phone.gallery.access())
}

/** The function asks for the access to the photos. */
@Composable
fun photoPermissionRequest(onResult: () -> Unit = {}): () -> Unit {
    val ui = LocalUi.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        ui.phone.photoBackup.scan()
        onResult()
    }
    return { launcher.launch(Gallery.PERMISSIONS) }
}

@Composable
fun PhotoPermission(onResult: () -> Unit = {}) {
    val context = LocalContext.current
    val request = photoPermissionRequest(onResult)
    Section(stringResource(R.string.photo_permission)) {
        Text(stringResource(R.string.photo_permission_text))
        Button(onClick = request) { Text(stringResource(R.string.allow)) }
        // permissions denied twice can only be changed there
        TextButton(onClick = { openAppSettings(context) }) { Text(stringResource(R.string.open_app_settings)) }
    }
}

/** What is not backed up, and why. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PhotoBackupStatus(state: PhotoBackupState, navigation: NavController) {
    val ui = LocalUi.current
    val overview = state.overview
    val backup = overview.settings.backup()
    val notImported = if (backup) state.status?.notImported() ?: 0 else 0
    val notBackedUp = overview.notBackedUp.size
    val onlyOther = overview.onlyOther.size
    Column(Modifier.fillMaxWidth().testTag("photoBackupStatus"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (notImported > 0)
            Text(pluralStringResource(R.plurals.photos_not_imported, notImported, notImported))
        if (notBackedUp > 0)
            Text(pluralStringResource(R.plurals.photos_not_backed_up, notBackedUp, notBackedUp))
        if (onlyOther > 0) {
            Text(pluralStringResource(R.plurals.photos_only_other, onlyOther, onlyOther,
                overview.onlyOtherNames.sorted().joinToString()))
            Muted(stringResource(R.string.photos_only_other_hint))
        }
        if (overview.count > 0 && notImported + notBackedUp + onlyOther == 0 && state.status?.waiting() != Waiting.NOT_PERMITTED)
            Text(stringResource(R.string.photos_all_backed_up))
        if (notImported + notBackedUp > 0 || state.status?.waiting() == Waiting.NOT_PERMITTED)
            reason(ui, state)?.let { Muted(it) }
    }
    if (backup && state.access == Gallery.Access.NONE)
        PhotoPermission()
    if (backup && state.access == Gallery.Access.SELECTED) {
        val request = photoPermissionRequest()
        Muted(stringResource(R.string.photos_selected_only))
        OutlinedButton(onClick = request) { Text(stringResource(R.string.allow_all_photos)) }
    }
    if (overview.settings.oneOtherDevice() && overview.keep == PhotoKeep.NONE && overview.destinations().size >= 2) {
        Muted(stringResource(R.string.require_two_hint))
        OutlinedButton(onClick = {
            ui.run(R.string.action_failed) {
                ui.device.photos.setSettings(state.profile) { it.withOneOtherDevice(false) }
            }
        }) { Text(stringResource(R.string.require_two)) }
    }
    if (overview.failures > 0)
        TextButton(onClick = { navigation.navigate("photoFailures") }) {
            Text(pluralStringResource(R.plurals.photo_failures, overview.failures, overview.failures))
        }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!backup)
            Button(onClick = { navigation.navigate("photoBackup") }) { Text(stringResource(R.string.back_up_photos)) }
        OutlinedButton(onClick = { navigation.navigate("addPhotos") }) { Text(stringResource(R.string.add_photos)) }
        if (backup)
            OutlinedButton(onClick = { navigation.navigate("freeUpSpace") }) { Text(stringResource(R.string.free_up_space)) }
        OutlinedButton(onClick = { navigation.navigate("recycleBin") }) { Text(stringResource(R.string.recycle_bin)) }
        OutlinedButton(onClick = { navigation.navigate("photoSettings") }) { Text(stringResource(R.string.photo_settings)) }
    }
}

/** Why the backup is not complete yet. The most important one, as the user can only do one thing at a time. */
private fun reason(ui: Ui, state: PhotoBackupState): String? {
    val overview = state.overview
    val full = overview.destinations().filter { it.noSpace() }
    return when (if (overview.settings.backup()) state.status?.waiting() else null) {
        Waiting.NOT_PERMITTED -> null // has a section of its own
        Waiting.SPACE -> ui.text(R.string.backup_no_space)
        Waiting.UNREADABLE -> ui.text(R.string.backup_unreadable)
        else -> when {
            overview.others.isEmpty() -> ui.text(R.string.backup_no_device)
            overview.lacksDestinations() -> ui.text(R.string.backup_lacks_devices)
            full.isNotEmpty() -> ui.text(R.string.backup_device_full, full.joinToString { it.name() })
            state.notReached.isNotEmpty() ->
                ui.text(R.string.backup_not_reached, state.notReached.joinToString { it.name() })
            state.status?.waiting() == Waiting.CHARGING -> ui.text(R.string.backup_charging)
            else -> ui.text(R.string.backup_continues)
        }
    }
}

// ----------------------------------------------------------------------
// Choices
// ----------------------------------------------------------------------

@Composable
fun CheckRow(text: String, checked: Boolean, tag: String, count: Int? = null, onChange: (Boolean) -> Unit) =
    Row(Modifier.fillMaxWidth().testTag(tag).toggleable(checked, role = Role.Checkbox, onValueChange = onChange),
        Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Checkbox(checked, null)
        Text(text, Modifier.weight(1f))
        if (count != null)
            Muted(count.toString())
    }

@Composable
private fun Option(tag: String, text: String, explanation: String, selected: Boolean, enabled: Boolean = true, onSelect: () -> Unit) =
    Row(Modifier.fillMaxWidth().selectable(selected, enabled, Role.RadioButton, onClick = onSelect).testTag(tag).padding(vertical = 4.dp)) {
        RadioButton(selected, null, Modifier.padding(end = 12.dp), enabled)
        Column {
            Text(text)
            Muted(explanation)
        }
    }

/** @param onCompare `null` if this phone cannot reduce photos */
@Composable
private fun QualitySection(selected: PhotoQuality, onCompare: (() -> Unit)?, onSelect: (PhotoQuality) -> Unit) =
    Section(stringResource(R.string.quality_of_new_photos)) {
        var entering by rememberSaveable { mutableStateOf(false) }
        for (quality in PhotoQuality.CHOICES)
            Option("quality${quality.targetScore()}", qualityName(quality), stringResource(when (quality) {
                PhotoQuality.BEST -> R.string.quality_best_help
                PhotoQuality.NO_VISIBLE_DIFFERENCE -> R.string.quality_no_difference_help
                else -> R.string.quality_unless_enlarged_help
            }), quality == selected) { onSelect(quality) }
        // also if it was entered on another device
        Option("qualityOwn", if (selected.isOwnTarget) qualityName(selected) else stringResource(R.string.quality_own),
            stringResource(R.string.quality_own_help), selected.isOwnTarget) { entering = true }
        Muted(stringResource(R.string.quality_note))
        if (onCompare != null)
            OutlinedButton(onClick = onCompare, Modifier.testTag("comparePhotos")) { Text(stringResource(R.string.compare_own_photos)) }
        if (entering)
            OwnTargetDialog(selected.takeIf { it.isOwnTarget }, stringResource(R.string.ok), { entering = false }) {
                entering = false
                onSelect(it)
            }
    }

/** Says that passing on to a single device is no backup. */
@Composable
private fun OnlyOneCopyDialog(device: String, navigation: NavController, onDismiss: () -> Unit,
    originalsRemoved: Boolean, onContinue: () -> Unit) =
    AlertDialog(onDismissRequest = onDismiss, title = { Text(stringResource(R.string.only_one_copy)) },
        text = {
            Text(stringResource(R.string.only_one_copy_text, device) +
                if (originalsRemoved) "\n\n" + stringResource(R.string.only_one_copy_originals) else "")
        },
        confirmButton = {
            TextButton(onClick = {
                onDismiss()
                navigation.navigate("addDevice")
            }) { Text(stringResource(R.string.add_a_device)) }
        },
        dismissButton = {
            TextButton(onClick = {
                onDismiss()
                onContinue()
            }) { Text(stringResource(R.string.continue_one_copy)) }
        })

@Composable
private fun rememberBackupState(): PhotoBackupState? {
    val state by deviceValue<PhotoBackupState?>(initial = null) { readPhotoBackup(this) }
    return state
}

/** Switches the backup on, or changes it. */
@Composable
fun PhotoBackupScreen(navigation: NavController, onBack: () -> Unit) {
    val ui = LocalUi.current
    val state = rememberBackupState()
    var access by remember { mutableStateOf(ui.phone.gallery.access()) }
    // could have been changed in the settings
    LifecycleEventEffect(Lifecycle.Event.ON_START) { access = ui.phone.gallery.access() }
    val albums by produceState<List<Gallery.Album>?>(null, access) {
        value = if (access == Gallery.Access.NONE) null else withContext(Dispatchers.IO) {
            try {
                ui.phone.gallery.albums()
            } catch (e: IOException) {
                emptyList()
            }
        }
    }
    var selected by remember { mutableStateOf<Set<String>?>(null) }
    var keep by remember { mutableStateOf<PhotoKeep?>(null) }
    var quality by remember { mutableStateOf<PhotoQuality?>(null) }
    var removing by remember { mutableStateOf<Boolean?>(null) }
    var confirming by remember { mutableStateOf(false) }
    val source = remember { reducingSource(ui) }
    var comparing by rememberSaveable { mutableStateOf(false) }
    // only once, not to replace what the user has chosen
    LaunchedEffect(state != null, albums != null) {
        val overview = state?.overview ?: return@LaunchedEffect
        val available = albums ?: return@LaunchedEffect
        if (selected == null)
            selected = if (overview.settings.backup()) overview.settings.albums()
                else available.filter { it.camera }.map { it.id }.toSet()
        if (quality == null)
            quality = overview.quality
        if (removing == null)
            removing = overview.settings.originals().remove()
        if (keep == null)
            keep = when {
                overview.settings.backup() || overview.keep != PhotoKeep.IMPORTED -> overview.keep
                overview.destinations().size >= 2 -> PhotoKeep.NONE
                else -> PhotoKeep.IMPORTED
            }
    }
    val compared = quality
    if (comparing && source != null && compared != null) {
        // not a destination of its own, so the other choices remain
        PhotoComparisonScreen(source, compared, { comparing = false }) {
            quality = it
            comparing = false
        }
        return
    }
    DetailScreen(stringResource(R.string.back_up_photos), onBack) { padding ->
        ScrollColumn(padding) {
            if (access == Gallery.Access.NONE) {
                PhotoPermission { access = ui.phone.gallery.access() }
                return@ScrollColumn
            }
            val overview = state?.overview ?: return@ScrollColumn
            val available = albums ?: return@ScrollColumn
            val chosen = selected ?: return@ScrollColumn
            val choice = keep ?: return@ScrollColumn
            val chosenQuality = quality ?: return@ScrollColumn
            val remove = removing ?: return@ScrollColumn
            val destinations = overview.destinations()
            fun save(backup: Boolean, oneOtherDevice: Boolean) {
                ui.run(R.string.action_failed) {
                    // first, as the backup starts immediately
                    if (backup)
                        ui.device.photos.setQuality(state.profile, chosenQuality)
                    ui.device.photos.setSettings(state.profile) {
                        val originals = it.originals()
                        it.withBackup(backup, chosen).withOneOtherDevice(oneOtherDevice).withOriginals(
                            Originals(remove, originals.keepRecentDays(), originals.keepAlbums()))
                    }
                    if (backup && choice != overview.keep)
                        ui.device.photos.setKeep(state.profile, choice)
                }
                onBack()
            }
            Section(stringResource(R.string.albums_on_phone)) {
                if (available.isEmpty())
                    Muted(stringResource(R.string.gallery_empty))
                for (album in available)
                    CheckRow(album.name, album.id in chosen, "galleryAlbum", album.count) {
                        selected = if (it) chosen + album.id else chosen - album.id
                    }
            }
            Section(stringResource(R.string.copies)) {
                if (choice == PhotoKeep.ALL)
                    Text(stringResource(R.string.keeps_all))
                else {
                    Option("passOn", stringResource(R.string.pass_on), stringResource(
                        if (destinations.isEmpty()) R.string.pass_on_disabled else R.string.pass_on_help),
                        choice == PhotoKeep.NONE, destinations.isNotEmpty()) { keep = PhotoKeep.NONE }
                    Option("keepHere", stringResource(R.string.keep_here), stringResource(R.string.keep_here_help),
                        choice == PhotoKeep.IMPORTED) { keep = PhotoKeep.IMPORTED }
                }
            }
            QualitySection(chosenQuality, if (source == null) null else { { comparing = true } }) { quality = it }
            CheckRow(stringResource(R.string.remove_originals_option), remove, "removeOriginals") { removing = it }
            if (remove)
                Muted(stringResource(if (choice == PhotoKeep.NONE) R.string.remove_originals_help
                    else R.string.remove_originals_help_kept))
            Muted(stringResource(R.string.backup_help))
            Button(enabled = chosen.isNotEmpty(), modifier = Modifier.testTag("startBackup"), onClick = {
                val alreadyAccepted = overview.settings.oneOtherDevice() && overview.keep == PhotoKeep.NONE
                if (choice == PhotoKeep.NONE && destinations.size == 1 && !alreadyAccepted)
                    confirming = true
                else
                    save(true, choice == PhotoKeep.NONE && alreadyAccepted)
            }) { Text(stringResource(if (overview.settings.backup()) R.string.save else R.string.start_backup)) }
            if (overview.settings.backup())
                OutlinedButton(onClick = { save(false, overview.settings.oneOtherDevice()) }) {
                    Text(stringResource(R.string.stop_backup))
                }
            if (confirming)
                OnlyOneCopyDialog(destinations.firstOrNull()?.name().orEmpty(), navigation, { confirming = false }, remove) {
                    save(true, true)
                }
        }
    }
}

private val CACHE_SIZES = listOf(100_000_000L, 500_000_000L, 1_000_000_000L, 2_000_000_000L, 5_000_000_000L)

private class KeepWarning(val keep: PhotoKeep, val title: String, val text: String)

/** What this phone keeps, and which previews. Changes are applied immediately. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PhotoSettingsScreen(navigation: NavController, onBack: () -> Unit) {
    val ui = LocalUi.current
    val context = LocalContext.current
    val state = rememberBackupState()
    var warning by remember { mutableStateOf<KeepWarning?>(null) }
    var confirming by remember { mutableStateOf(false) }
    val space by deviceValue<Pair<Long, Long>?>(initial = null) {
        device.photoContents.availableBytes() to device.photoContents.cacheBytes()
    }
    val source = remember { reducingSource(ui) }
    var comparing by rememberSaveable { mutableStateOf(false) }
    fun setQuality(quality: PhotoQuality) {
        val profile = state?.profile ?: return
        ui.run(R.string.action_failed) { ui.device.photos.setQuality(profile, quality) }
    }
    val current = state?.overview?.quality
    if (comparing && source != null && current != null) {
        PhotoComparisonScreen(source, current, { comparing = false }) {
            setQuality(it)
            comparing = false
        }
        return
    }
    DetailScreen(stringResource(R.string.photo_settings), onBack) { padding ->
        ScrollColumn(padding) {
            val overview = state?.overview ?: return@ScrollColumn
            val (available, cache) = space ?: return@ScrollColumn
            fun setKeep(keep: PhotoKeep, oneOtherDevice: Boolean = false) = ui.run(R.string.action_failed) {
                ui.device.photos.setSettings(state.profile) { it.withOneOtherDevice(oneOtherDevice) }
                ui.device.photos.setKeep(state.profile, keep)
            }
            /** After the user knows the consequences of not keeping all photos anymore. */
            fun choose(keep: PhotoKeep) {
                if (keep == PhotoKeep.NONE && overview.destinations().size == 1)
                    confirming = true
                else
                    setKeep(keep)
            }
            fun select(keep: PhotoKeep) {
                if (keep == overview.keep)
                    return
                if (keep == PhotoKeep.ALL) {
                    if (overview.missingBytes > available)
                        warning = KeepWarning(keep, ui.text(R.string.keep_all_no_space),
                            ui.text(R.string.keep_all_no_space_text, size(context, overview.missingBytes), size(context, available)))
                    else
                        setKeep(keep)
                    return
                }
                if (overview.keep != PhotoKeep.ALL) {
                    choose(keep)
                    return
                }
                ui.run(R.string.action_failed) {
                    val count = ui.device.photoOverview.withoutKeeping(state.profile)
                    withContext(Dispatchers.Main) {
                        if (count == null)
                            choose(keep)
                        else
                            warning = KeepWarning(keep, ui.text(R.string.keep_less),
                                ui.app.resources.getQuantityString(R.plurals.keep_less_text, count, count))
                    }
                }
            }
            Section(stringResource(R.string.this_phone_keeps)) {
                Option("keepAll", stringResource(R.string.keep_all), stringResource(R.string.keep_all_help,
                    size(context, overview.bytes), size(context, available)), overview.keep == PhotoKeep.ALL) { select(PhotoKeep.ALL) }
                Option("keepImported", stringResource(R.string.keep_imported), stringResource(R.string.keep_imported_help),
                    overview.keep == PhotoKeep.IMPORTED) { select(PhotoKeep.IMPORTED) }
                val possible = overview.destinations().isNotEmpty() || overview.keep == PhotoKeep.NONE
                Option("keepNone", stringResource(R.string.keep_none), stringResource(
                    if (possible) R.string.pass_on_help else R.string.pass_on_disabled),
                    overview.keep == PhotoKeep.NONE, possible) { select(PhotoKeep.NONE) }
            }
            QualitySection(overview.quality, if (source == null) null else { { comparing = true } }, ::setQuality)
            Section(stringResource(R.string.backup_of_phone)) {
                Text(stringResource(if (overview.settings.backup()) R.string.backup_on else R.string.backup_off))
                OutlinedButton(onClick = { navigation.navigate("photoBackup") }) {
                    Text(stringResource(if (overview.settings.backup()) R.string.change else R.string.back_up_photos))
                }
            }
            Section(stringResource(R.string.viewing_offline)) {
                Text(stringResource(R.string.download_previews))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (previews in PhotoPreviews.entries)
                        FilterChip(overview.settings.previews() == previews, {
                            ui.run(R.string.action_failed) {
                                ui.device.photos.setSettings(state.profile) { it.withPreviews(previews) }
                            }
                        }, {
                            Text(stringResource(when (previews) {
                                PhotoPreviews.OFF -> R.string.previews_off
                                PhotoPreviews.YEAR -> R.string.previews_year
                                PhotoPreviews.ALL -> R.string.previews_all
                            }))
                        })
                }
                Text(stringResource(R.string.space_for_viewed))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (bytes in (CACHE_SIZES + cache).distinct().sorted())
                        FilterChip(cache == bytes, {
                            ui.run(R.string.action_failed) { ui.device.photoContents.setCacheBytes(bytes) }
                        }, { Text(size(context, bytes)) })
                }
            }
            warning?.let { current ->
                ConfirmDialog(current.title, current.text, stringResource(R.string.change_anyway), { warning = null }) {
                    choose(current.keep)
                }
            }
            if (confirming)
                OnlyOneCopyDialog(overview.destinations().firstOrNull()?.name().orEmpty(), navigation,
                    { confirming = false }, overview.settings.originals().remove()) { setKeep(PhotoKeep.NONE, true) }
        }
    }
}

/** The files which are only on this phone, as they cannot be converted. */
@Composable
fun PhotoFailuresScreen(onBack: () -> Unit) {
    val state by deviceValue<List<Failure>?>(initial = null) {
        currentProfile()?.let { device.photoOverview.failures(it) }
    }
    DetailScreen(stringResource(R.string.photo_failures_title), onBack) { padding ->
        ScrollColumn(padding) {
            val failures = state ?: return@ScrollColumn
            Muted(stringResource(R.string.photo_failures_help))
            for (failure in failures)
                Column {
                    Text(failure.name())
                    Muted(stringResource(if (failure.damaged()) R.string.failure_damaged else R.string.failure_unsupported))
                }
        }
    }
}

/** What happens to the photos when a device is removed. `null` if nothing. */
fun consequence(ui: Ui, remaining: Remaining, thisPhone: Boolean): String? = listOfNotNull(
    remaining.lost().takeIf { it > 0 }?.let {
        ui.app.resources.getQuantityString(if (thisPhone) R.plurals.photos_lost_here else R.plurals.photos_lost_there, it, it)
    },
    remaining.single().takeIf { it > 0 }?.let { ui.app.resources.getQuantityString(R.plurals.photos_single, it, it) },
).joinToString("\n\n").ifEmpty { null }
