package io.github.ruediste.p2psync.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.github.ruediste.p2psync.identity.FullGuid
import com.github.ruediste.p2psync.identity.ProfileId
import com.github.ruediste.p2psync.status.VersionAvailability
import io.github.ruediste.p2psync.R
import io.github.ruediste.p2psync.modifying

/** Shown instead of a function which requires a later version of the app on other devices. */
@Composable
fun VersionNotice(availability: VersionAvailability) {
    if (!availability.available() && availability.outdated().isNotEmpty())
        Muted(stringResource(R.string.version_unavailable, availability.outdated().joinToString()))
}

/**
 * Asks before activating a unit version although some devices do not support it yet. To be offered
 * next to the [VersionNotice] if [VersionAvailability.canActivate].
 */
@Composable
fun UseNowDialog(unit: FullGuid, version: Int, profile: ProfileId, availability: VersionAvailability, onDismiss: () -> Unit) {
    val ui = LocalUi.current
    ConfirmDialog(stringResource(R.string.use_now_title),
        stringResource(R.string.use_now_text, availability.outdated().joinToString()),
        stringResource(R.string.use_now), onDismiss) {
        ui.run(R.string.use_now_failed) {
            ui.device.modifying {
                val current = requireNotNull(ui.device.findAnyUnit(unit)) { "The data is not available anymore" }
                // otherwise, the last device has been updated in the meantime
                if (current.unitVersion() < version)
                    current.activateVersion(version, profile)
            }
        }
    }
}
