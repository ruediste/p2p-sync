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
import com.github.ruediste.p2psync.sync.Participant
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
    val state by deviceValue<Pair<List<Participant>, RequiredUpdate>?>(initial = null, poll = true) {
        currentProfile()?.let { device.status.devices(it) to device.status.requiredUpdate(it) }
    }
    val (devices, update) = state ?: return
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
            for (device in devices) {
                Text(device.name(), style = MaterialTheme.typography.titleSmall)
                Muted(when {
                    device.local() -> stringResource(R.string.device_local)
                    !StatusService.hasData(device) -> stringResource(R.string.device_receiving)
                    !device.behind() -> stringResource(R.string.device_up_to_date)
                    else -> stringResource(R.string.device_behind, ago(ui.app, device.acknowledgedMillis()))
                })
                if (device.outdated())
                    Muted(stringResource(R.string.device_outdated))
            }
            Button(onClick = { navigation.navigate("addDevice") }) { Text(stringResource(R.string.add_device)) }
        }
        OutlinedButton(onClick = { navigation.navigate("settings") }, Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.settings))
        }
        OutlinedButton(onClick = { navigation.navigate("profiles") }, Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.details))
        }
    }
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
        is StatusHint.SingleDevice ->
            // the next steps on the screen suggest the same
            if (tab == "messages" && read(profile) { it.messages.conversations(null, 1) }.isEmpty()) null
            else Hint(text(R.string.hint_single), R.string.add_device, "addDevice")
        is StatusHint.OutdatedDevice ->
            Hint(text(R.string.hint_outdated, hint.name(), ago(app, hint.upToDateMillis())), R.string.show_devices, "devices")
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
