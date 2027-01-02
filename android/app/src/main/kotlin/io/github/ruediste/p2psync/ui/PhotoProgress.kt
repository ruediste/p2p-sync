package io.github.ruediste.p2psync.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.github.ruediste.p2psync.identity.ProfileId
import com.github.ruediste.p2psync.photo.PhotoBackupAppCtrl.Reducing
import com.github.ruediste.p2psync.photo.PhotoComparisonAppCtrl
import io.github.ruediste.p2psync.R

/** The name of a photo, with an animation showing that the app is working, and how much has been done. */
@Composable
private fun PhotoProgress(text: String, part: Float, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.padding(end = 8.dp).size(16.dp), strokeWidth = 2.dp)
        Text(text, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
    }
    LinearProgressIndicator({ part }, Modifier.fillMaxWidth())
}

/** What is done by the comparison, which can be cancelled and continued. */
@Composable
fun ComparisonProgress(comparison: PhotoComparisonAppCtrl) {
    val running = comparison.isRunning
    val current = comparison.current()
    if (running)
        PhotoProgress(if (current == null) stringResource(R.string.loading)
            else stringResource(if (current.quality() == null) R.string.reading_named_photo else R.string.reducing_named_photo, current.name()),
            comparison.progress().toFloat(), Modifier.testTag("comparisonProgress"))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Muted(stringResource(if (running) R.string.reducing_photos else R.string.reducing_cancelled,
            comparison.completed(), comparison.count()), Modifier.weight(1f))
        TextButton(onClick = { if (running) comparison.cancel() else comparison.resume() }) {
            Text(stringResource(if (running) R.string.cancel else R.string.continue_))
        }
    }
}

/** The photo which is being reduced by the backup. Nothing at other times, as copying a file is fast. */
@Composable
fun BackupProgress(profile: ProfileId) {
    val reducing by deviceValue<Reducing?>(profile, initial = null, poll = true) { phone.photoBackup.reducing(profile) }
    reducing?.let {
        PhotoProgress(stringResource(R.string.reducing_named_photo, it.name()), it.part().toFloat(), Modifier.testTag("backupProgress"))
        Muted(stringResource(R.string.reducing_takes_long))
    }
}

/** Whether photos added to this profile are reduced, which takes long. Must not be called on the main thread. */
fun reducesPhotos(ui: Ui, profile: ProfileId): Boolean =
    ui.device.photos.quality(profile).isReduced && reducingSource(ui) != null

// ----------------------------------------------------------------------
// Choices needing little space
// ----------------------------------------------------------------------

/**
 * Shows the current choice, and the others when tapping it.
 *
 * @param content receives a function closing the menu
 */
@Composable
fun ChoiceMenu(text: String, tag: String, content: @Composable (close: () -> Unit) -> Unit) = Box {
    var expanded by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { expanded = true }, Modifier.testTag(tag)) {
        Text(text, Modifier.weight(1f, fill = false))
        Icon(painterResource(R.drawable.ic_expand), null, Modifier.padding(start = 4.dp).size(20.dp))
    }
    DropdownMenu(expanded, { expanded = false }) { content { expanded = false } }
}

@Composable
fun Choice(text: String, tag: String, selected: Boolean, onSelect: () -> Unit) =
    DropdownMenuItem({ Text(text) }, onSelect, Modifier.testTag(tag), leadingIcon = { RadioButton(selected, null) })
