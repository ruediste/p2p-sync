package io.github.ruediste.p2psync.ui

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.github.ruediste.p2psync.identity.ProfileId
import com.github.ruediste.p2psync.photo.MissingPhotos
import com.github.ruediste.p2psync.reception.ReceptionOverview
import com.github.ruediste.p2psync.reception.ReceptionWarning
import com.github.ruediste.p2psync.sync.SyncUnitType
import io.github.ruediste.p2psync.R
import java.time.Instant

/** The choices after how many days to warn, 0 for never. */
private val WARNING_DAYS = listOf(1, 3, 7, 14, 30, 0)

/** Something has been missing for too long. */
fun Ui.warningText(warning: ReceptionWarning): String {
    fun date(time: Instant) = DateUtils.formatDateTime(app, time.toEpochMilli(), DateUtils.FORMAT_SHOW_DATE)
    fun name(name: String, local: Boolean) = if (local) text(R.string.device_local) else "“$name”"
    return when (warning) {
        is ReceptionWarning.OutdatedDevice ->
            text(R.string.warning_outdated, warning.device(), ago(app, warning.since().toEpochMilli()))
        is ReceptionWarning.MissingChanges -> text(R.string.warning_missing_changes,
            name(warning.device(), warning.local()), warning.author(), date(warning.since()))
        is ReceptionWarning.MissingFiles -> app.resources.getQuantityString(R.plurals.warning_missing_photos,
            warning.files(), name(warning.device(), warning.local()), warning.files(), date(warning.since())) +
                " " + text(reason(warning.reason()))
    }
}

private fun reason(reason: MissingPhotos.Reason) = when (reason) {
    MissingPhotos.Reason.NO_SPACE -> R.string.missing_no_space
    MissingPhotos.Reason.NOT_AVAILABLE -> R.string.missing_not_available
    MissingPhotos.Reason.NOT_TRANSFERRED -> R.string.missing_not_transferred
}

/** The photos which are not where they belong. Shows nothing if there are none. */
@Composable
fun MissingPhotosText(photos: MissingPhotos) {
    val app = LocalUi.current.app
    if (photos.files() == 0 && photos.waiting() == 0)
        return
    if (photos.files() > 0)
        Muted(pluralStringResource(R.plurals.photos_missing, photos.files(), photos.files(), size(app, photos.bytes())) +
                " " + stringResource(reason(photos.reason())))
    if (photos.waiting() > 0)
        Muted(pluralStringResource(R.plurals.photos_waiting, photos.waiting(), photos.waiting(),
            size(app, photos.waitingBytes())))
    // what other devices store is only known up to their last changes
    photos.asOf()?.toEpochMilli()?.takeIf { System.currentTimeMillis() - it > DateUtils.MINUTE_IN_MILLIS }?.let {
        Muted(stringResource(R.string.photos_as_of, ago(app, it)))
    }
}

/** Up to when each device has received the changes of the others, and when to be warned. */
@Composable
fun Reception(profile: ProfileId) {
    val ui = LocalUi.current
    val state by deviceValue<ReceptionOverview?>(profile, initial = null, poll = true) {
        device.reception.overview(profile, System.currentTimeMillis())
    }
    val overview = state ?: return
    if (overview.devices().isEmpty())
        return
    Text(stringResource(R.string.reception), style = MaterialTheme.typography.titleMedium)
    for (receiver in overview.devices()) {
        Text(receiver.name(), style = MaterialTheme.typography.titleSmall)
        if (receiver.authors().isEmpty())
            Muted(stringResource(R.string.reception_single))
        for (author in receiver.authors()) {
            Muted(author.until()?.let {
                stringResource(R.string.reception_until, author.name(), dateTime(ui.app, it.toEpochMilli()))
            } ?: stringResource(R.string.reception_unknown, author.name()))
            for (unit in author.units())
                Muted(unitName(unit) + ": " + (unit.until()?.let { dateTime(ui.app, it.toEpochMilli()) }
                    ?: stringResource(R.string.reception_not_received)), Modifier.padding(start = 16.dp))
        }
    }
    var expanded by remember { mutableStateOf(false) }
    Muted(stringResource(R.string.warning_days))
    Box {
        OutlinedButton(onClick = { expanded = true }, Modifier.testTag("missingChangesWarning")) {
            Text(warningDays(overview.warningDays()))
        }
        DropdownMenu(expanded, { expanded = false }) {
            for (days in WARNING_DAYS)
                DropdownMenuItem({ Text(warningDays(days)) }, {
                    expanded = false
                    ui.run(R.string.action_failed) { ui.device.reception.setWarningDays(profile, days) }
                })
        }
    }
}

@Composable
private fun warningDays(days: Int) = when (days) {
    0 -> stringResource(R.string.warning_never)
    7 -> stringResource(R.string.warning_week)
    14 -> stringResource(R.string.warning_two_weeks)
    30 -> stringResource(R.string.warning_month)
    else -> pluralStringResource(R.plurals.warning_days, days, days)
}

@Composable
private fun unitName(unit: ReceptionOverview.UnitReception) = when (unit.type()!!) {
    SyncUnitType.PROFILE -> stringResource(R.string.reception_profile)
    SyncUnitType.PHOTO_LIBRARY -> stringResource(R.string.reception_library)
    SyncUnitType.SHARED_FOLDER -> stringResource(R.string.reception_folder, unit.label())
    SyncUnitType.PHOTO_ALBUM -> stringResource(R.string.reception_album, unit.label())
}
