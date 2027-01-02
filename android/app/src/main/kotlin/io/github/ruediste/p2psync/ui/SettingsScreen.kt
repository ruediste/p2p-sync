package io.github.ruediste.p2psync.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.provider.Settings as SystemSettings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.github.ruediste.p2psync.device.NetworkAppCtrl
import com.github.ruediste.p2psync.status.OtherDevices
import com.github.ruediste.p2psync.sync.SyncWindowRules
import io.github.ruediste.p2psync.R
import io.github.ruediste.p2psync.Settings
import io.github.ruediste.p2psync.background.SyncScheduler
import io.github.ruediste.p2psync.platform.Notifications
import io.github.ruediste.p2psync.platform.WifiMonitor
import java.time.Duration
import java.time.Instant

private class SyncState(val network: NetworkAppCtrl.State, val problem: String?, val others: OtherDevices?,
    val wifi: WifiMonitor.Status, val interval: Duration?, val next: Instant?, val exactAlarms: Boolean,
    val batteryExempt: Boolean, val notifications: Boolean, val localNetwork: Boolean, val windows: List<Settings.Window>)

/** The access and permissions: whether this phone can synchronize, now and in the background. */
@SuppressLint("BatteryLife")
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(padding: PaddingValues) {
    val ui = LocalUi.current
    val context = LocalContext.current
    val requestPermissions = permissionRequest()
    val state by deviceValue<SyncState?>(initial = null, poll = true) {
        val network = phone.network
        SyncState(network.state(), network.problem(), currentProfile()?.let { device.status.otherDevices(it) }, phone.wifi.status.value,
            app.settings.syncInterval, SyncScheduler.nextWindow(app), SyncScheduler.canUseExactAlarms(app),
            SyncScheduler.isExemptFromBatteryOptimization(app), Notifications.arePermitted(app),
            WifiMonitor.hasPermission(app), app.settings.windows().take(10))
    }
    val current = state ?: return
    fun open(action: String, withPackage: Boolean = true) = context.startActivity(
        Intent(action).apply { if (withPackage) data = Uri.fromParts("package", context.packageName, null) })

    ScrollColumn(padding) {
        Section(stringResource(R.string.now)) {
            Text(when {
                current.wifi == WifiMonitor.Status.NOT_CONNECTED -> stringResource(R.string.network_not_connected)
                current.wifi == WifiMonitor.Status.METERED -> stringResource(R.string.network_metered)
                current.wifi == WifiMonitor.Status.NOT_PERMITTED -> stringResource(R.string.network_not_permitted)
                current.network == NetworkAppCtrl.State.FAILED -> current.problem.orEmpty()
                current.network != NetworkAppCtrl.State.RUNNING -> stringResource(R.string.connecting)
                else -> stringResource(R.string.wifi_connected)
            })
            if (current.network == NetworkAppCtrl.State.RUNNING)
                current.others?.let { Muted(ui.otherDevicesText(it, stringResource(R.string.unit_profile))) }
            if (current.network == NetworkAppCtrl.State.RUNNING)
                Button(onClick = { ui.syncNow() }) {
                    Text(stringResource(R.string.sync_now))
                }
            SettingSwitch(stringResource(R.string.use_metered), ui.app.settings.useMeteredNetworks) {
                ui.app.settings.useMeteredNetworks = it
                ui.phone.wifi.update()
            }
        }
        Section(stringResource(R.string.background)) {
            Muted(stringResource(R.string.background_help))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (interval in SyncWindowRules.INTERVALS + null)
                    FilterChip(current.interval == interval, {
                        ui.app.settings.syncInterval = interval
                        SyncScheduler.schedule(ui.app)
                    }, {
                        Text(when {
                            interval == null -> stringResource(R.string.never)
                            interval < Duration.ofHours(1) -> stringResource(R.string.minutes, interval.toMinutes())
                            else -> stringResource(R.string.hours, interval.toHours())
                        })
                    })
            }
            current.next?.let { Text(stringResource(R.string.next_window, shortTime(context, it.toEpochMilli()))) }
        }
        if (current.interval != null || !current.localNetwork)
            Section(stringResource(R.string.permissions)) {
                Permission(R.string.permission_network, R.string.permission_network_text, current.localNetwork) { requestPermissions() }
                Permission(R.string.permission_alarm, R.string.permission_alarm_text, current.exactAlarms) {
                    open(SystemSettings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                }
                Permission(R.string.permission_battery, R.string.permission_battery_text, current.batteryExempt) {
                    // the direct request requires a permission restricted by Google Play
                    open(SystemSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, withPackage = false)
                }
                Permission(R.string.permission_notifications, R.string.permission_notifications_text, current.notifications) {
                    requestPermissions()
                }
                // permissions denied twice can only be changed there
                OutlinedButton(onClick = { open(SystemSettings.ACTION_APPLICATION_DETAILS_SETTINGS) }) {
                    Text(stringResource(R.string.app_settings))
                }
            }
        if (current.windows.isNotEmpty())
            Section(stringResource(R.string.last_windows)) {
                for (window in current.windows) {
                    val seconds = Duration.between(window.start, window.end).toSeconds()
                    val duration = if (seconds < 120) stringResource(R.string.seconds, seconds)
                    else stringResource(R.string.minutes, seconds / 60)
                    Text(dateTime(context, window.start.toEpochMilli()))
                    Muted(window.problem ?: pluralStringResource(R.plurals.window_result, window.peers, window.peers, duration))
                }
            }
        About()
    }
}

@Composable
private fun Permission(title: Int, text: Int, granted: Boolean, onRequest: () -> Unit) {
    Text(stringResource(title), style = MaterialTheme.typography.titleSmall)
    if (granted)
        Text(stringResource(R.string.allowed), color = MaterialTheme.colorScheme.primary)
    else {
        Muted(stringResource(text))
        OutlinedButton(onClick = onRequest) { Text(stringResource(R.string.allow)) }
    }
}
