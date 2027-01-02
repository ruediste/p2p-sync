package io.github.ruediste.p2psync.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.github.ruediste.p2psync.status.StatusHint
import com.github.ruediste.p2psync.status.StatusService
import com.github.ruediste.p2psync.status.RequiredUpdate
import com.github.ruediste.p2psync.status.Suggestion
import com.github.ruediste.p2psync.status.SyncOverview
import com.github.ruediste.p2psync.sync.SyncProblem
import com.github.ruediste.p2psync.sync.SyncUnitType
import io.github.ruediste.p2psync.R
import io.github.ruediste.p2psync.background.SyncScheduler
import io.github.ruediste.p2psync.platform.WifiMonitor

/**
 * "My devices": whether the data of the current profile is on several devices. Leads to adding a
 * device, the settings and the technical details.
 */
@Composable
fun DevicesScreen(padding: PaddingValues, navigation: NavController) {
    val ui = LocalUi.current
    val state by deviceValue<Pair<SyncOverview, RequiredUpdate>?>(initial = null, poll = true) {
        currentProfile()?.let { device.status.syncOverview(it) to device.status.requiredUpdate(it) }
    }
    val (overview, update) = state ?: return
    val devices = overview.devices().map { it.device() }
    val withData = devices.count(StatusService::hasData)
    ScrollColumn(padding) {
        Section(stringResource(R.string.my_devices)) {
            Text(when {
                // downloading the data does not work before the update
                update == RequiredUpdate.TO_JOIN -> stringResource(R.string.update_to_join)
                withData == 0 -> stringResource(R.string.devices_unavailable)
                withData > 1 -> pluralStringResource(R.plurals.devices_safe, withData, withData)
                devices.size == 1 -> stringResource(R.string.devices_single)
                else -> stringResource(R.string.devices_receiving)
            }, Modifier.testTag("devicesSummary"))
            // otherwise, the summary tells it
            if (overview.state() != SyncOverview.State.SINGLE_DEVICE)
                Muted(overviewText(overview), Modifier.testTag("syncOverview"))
            for (warning in overview.warnings())
                Text(ui.warningText(warning), Modifier.testTag("devicesWarning"), color = MaterialTheme.colorScheme.error)
            for (sync in overview.devices()) {
                val device = sync.device()
                Text(device.name(), style = MaterialTheme.typography.titleSmall)
                if (device.local())
                    Muted(stringResource(R.string.device_local))
                if (!StatusService.hasData(device))
                    Muted(stringResource(R.string.device_receiving))
                else sync.reception()?.lastUpdated()?.let {
                    Muted(stringResource(R.string.device_last_updated, ago(ui.app, it.toEpochMilli())))
                }
                sync.photos()?.let { MissingPhotosText(it) }
                if (device.outdated())
                    Muted(stringResource(R.string.device_outdated))
                if (!device.local())
                    Muted(stringResource(if (sync.connected()) R.string.device_connected else R.string.device_not_connected))
                sync.problem()?.let { Muted(problemText(it)) }
            }
            Button(onClick = { navigation.navigate("addDevice") }) { Text(stringResource(R.string.add_device)) }
            OutlinedButton(onClick = { ui.syncNow() }) {
                Text(stringResource(R.string.sync_now))
            }
        }
        OutlinedButton(onClick = { navigation.navigate("settings") }, Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.settings))
        }
        OutlinedButton(onClick = { navigation.navigate("profiles") }, Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.details))
        }
    }
}

/** What is happening at the moment. */
@Composable
private fun overviewText(overview: SyncOverview): String {
    val context = LocalUi.current.app
    return when (overview.state()!!) {
        SyncOverview.State.UPDATE_REQUIRED -> stringResource(R.string.sync_update_required)
        SyncOverview.State.SYNCHRONIZING -> overview.transfers().map {
            stringResource(when (it.type()) {
                null -> R.string.sync_photos
                SyncUnitType.PROFILE -> R.string.sync_profile
                SyncUnitType.SHARED_FOLDER -> R.string.sync_folder
                SyncUnitType.PHOTO_LIBRARY -> R.string.sync_library
                SyncUnitType.PHOTO_ALBUM -> R.string.sync_album
            }, it.deviceName(), size(context, it.bytes()))
        }.joinToString("\n")
        SyncOverview.State.PROBLEM -> stringResource(R.string.sync_problem)
        SyncOverview.State.CONNECTED -> overview.connectedDevices().toInt().let {
            pluralStringResource(R.plurals.sync_connected, it, it)
        }
        SyncOverview.State.NOT_CONNECTED -> overview.lastSynchronized()?.let {
            stringResource(R.string.sync_not_connected_since, ago(context, it.toEpochMilli()))
        } ?: stringResource(R.string.sync_not_connected)
        SyncOverview.State.SINGLE_DEVICE -> ""
    }
}

/** What is wrong, what the user can do, and when it is tried again. */
@Composable
private fun problemText(problem: SyncProblem): String {
    val context = LocalUi.current.app
    val text = stringResource(when (problem.kind()!!) {
        SyncProblem.Kind.UNREACHABLE -> R.string.problem_unreachable
        SyncProblem.Kind.TRANSFER_FAILED ->
            if (problem.photoFiles()) R.string.problem_photos else R.string.problem_transfer
        SyncProblem.Kind.INVALID_DATA -> R.string.problem_invalid
        SyncProblem.Kind.NOT_ACCEPTED -> R.string.problem_not_accepted
        SyncProblem.Kind.MISSING_CHANGES -> R.string.problem_missing_changes
        SyncProblem.Kind.THIS_DEVICE_REMOVED -> R.string.problem_this_removed
        SyncProblem.Kind.OTHER_DEVICE_REMOVED -> R.string.problem_other_removed
        SyncProblem.Kind.NO_ACCESS -> R.string.problem_no_access
    })
    val since = stringResource(R.string.problem_since, shortTime(context, problem.since().toEpochMilli()))
    val next = problem.nextAttempt()?.let {
        " " + stringResource(R.string.problem_next, shortTime(context, it.toEpochMilli()))
    }.orEmpty()
    return "$text $since$next"
}

/** The connections to others, and the technical messages of the problems. */
@Composable
fun OtherConnections() {
    val state by deviceValue<SyncOverview?>(initial = null, poll = true) {
        currentProfile()?.let { device.status.syncOverview(it) }
    }
    val overview = state ?: return
    val connected = overview.others() + if (overview.unknown() == 0) emptyList()
        else listOf(pluralStringResource(R.plurals.unknown_devices, overview.unknown(), overview.unknown()))
    if (connected.isNotEmpty())
        Muted(stringResource(R.string.also_connected, connected.joinToString()))
    for (problem in overview.unknownProblems())
        Muted(stringResource(R.string.unknown_device_problem, problemText(problem) + " " + problem.details()))
    for (sync in overview.devices())
        sync.problem()?.let { Muted(sync.device().name() + ": " + it.details()) }
}

private class Hint(val text: String, val action: Int? = null, val route: String = "")

private fun Ui.hint(tab: String?): Hint? {
    val profile = currentProfile() ?: return null
    // these are more important than anything else, and specific to phones
    val wifi = phone.wifi.status.value
    if (wifi == WifiMonitor.Status.NOT_PERMITTED)
        return Hint(text(R.string.hint_not_permitted), R.string.change_this, "settings")
    if (wifi == WifiMonitor.Status.METERED)
        return Hint(text(R.string.hint_metered), R.string.change_this, "settings")
    // if the user does not want to synchronize in the background, there is nothing to change
    val permitted = app.settings.syncInterval == null ||
            SyncScheduler.canUseExactAlarms(app) && SyncScheduler.isExemptFromBatteryOptimization(app)
    val hint = device.status.hint(profile, wifi == WifiMonitor.Status.AVAILABLE, permitted, System.currentTimeMillis())
        .orElse(null) ?: return null
    return when (hint) {
        is StatusHint.UpdateRequired -> Hint(text(
            if (hint.update() == RequiredUpdate.TO_JOIN) R.string.update_to_join else R.string.update_to_receive))
        is StatusHint.NoNetwork -> Hint(text(R.string.hint_no_wifi))
        is StatusHint.MissingPermission -> Hint(text(R.string.hint_background), R.string.change_this, "settings")
        is StatusHint.SyncFailing ->
            Hint(text(R.string.hint_sync_failing, hint.device()), R.string.show_devices, "devices")
        is StatusHint.SingleDevice ->
            // the screen suggests the same
            if (tab == "messages" && Suggestion.ADD_DEVICE in device.suggestions.suggestions(profile)) null
            else Hint(text(R.string.hint_single), R.string.add_device, "addDevice")
        is StatusHint.MissingChanges -> Hint(warningText(hint.warning()), R.string.show_devices, "devices")
    }
}

/** Shown at the top of the main screens if there is something to know or to do. */
@Composable
fun StatusLine(tab: String?, open: (String) -> Unit) {
    val state by deviceValue<Hint?>(tab, initial = null, poll = true) { hint(tab) }
    val hint = state ?: return
    Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
        Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(hint.text, Modifier.weight(1f).testTag("statusHint"), style = MaterialTheme.typography.bodyMedium)
            if (hint.action != null)
                TextButton(onClick = { open(hint.route) }) { Text(stringResource(hint.action)) }
        }
    }
}
