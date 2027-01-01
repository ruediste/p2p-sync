package io.github.ruediste.p2psync.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.github.ruediste.p2psync.contact.BlockedStore.Blocked
import com.github.ruediste.p2psync.identity.ProfileId
import io.github.ruediste.p2psync.R

/** Blocks a person after asking. Returns the function to start. */
@Composable
fun blockPerson(profile: ProfileId, person: ProfileId, name: String): () -> Unit {
    val ui = LocalUi.current
    var confirm by rememberSaveable { mutableStateOf(false) }
    if (confirm)
        InformDialog(stringResource(R.string.block_title, name), stringResource(R.string.block_text),
            stringResource(R.string.block), name, false, { confirm = false }) { inform ->
            ui.run(R.string.action_failed) { ui.modify(profile) { it.blocked.block(person, name, inform) } }
        }
    return { confirm = true }
}

/** Asks whether to inform a person who is being blocked, or is blocked already. */
@Composable
private fun InformDialog(title: String, text: String, confirm: String, name: String, initial: Boolean, onDismiss: () -> Unit,
    onConfirm: (Boolean) -> Unit) {
    var inform by rememberSaveable { mutableStateOf(initial) }
    ConfirmDialog(title, {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(text)
            RadioOption("blockSilently", stringResource(R.string.block_silently, name),
                stringResource(R.string.block_silently_help), !inform) { inform = false }
            RadioOption("blockAndInform", stringResource(R.string.block_and_inform, name),
                stringResource(R.string.block_and_inform_help), inform) { inform = true }
        }
    }, confirm, onDismiss) { onConfirm(inform) }
}

/** Shows whether a blocked person is informed, and lets the user change it. */
@Composable
private fun BlockingChoice(profile: ProfileId, blocked: Blocked) {
    val ui = LocalUi.current
    var changing by rememberSaveable { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Muted(stringResource(if (blocked.informSender()) R.string.blocked_informed else R.string.blocked_silently),
            Modifier.weight(1f, fill = false).testTag("blockedChoice"))
        TextButton(onClick = { changing = true }, Modifier.testTag("changeBlocking")) {
            Text(stringResource(R.string.change_blocking))
        }
    }
    if (changing)
        InformDialog(stringResource(R.string.change_blocking_title, blocked.name()),
            stringResource(R.string.change_blocking_text), stringResource(R.string.change_blocking), blocked.name(),
            blocked.informSender(), { changing = false }) { inform ->
            ui.run(R.string.action_failed) { ui.modify(profile) { it.blocked.setInformSender(blocked.person(), inform) } }
        }
}

private fun Ui.unblock(profile: ProfileId, person: ProfileId, name: String) =
    run(R.string.action_failed, { message(text(R.string.unblocked, name)) }) {
        modify(profile) { it.blocked.unblock(person) }
    }

@Composable
fun UnblockButton(profile: ProfileId, person: ProfileId, name: String) {
    val ui = LocalUi.current
    OutlinedButton(onClick = { ui.unblock(profile, person, name) }) { Text(stringResource(R.string.unblock)) }
}

/** Shown above the messages of a blocked person. */
@Composable
fun BlockedNotice(profile: ProfileId, blocked: Blocked, name: String) =
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.person_blocked), Modifier.testTag("personBlocked"),
                color = MaterialTheme.colorScheme.error)
            BlockingChoice(profile, blocked)
        }
        UnblockButton(profile, blocked.person(), name)
    }

/** The blocked people, who do not have to be contacts. */
@Composable
fun BlockedScreen(padding: PaddingValues) {
    val people by deviceValue<Pair<ProfileId, List<Blocked>>?>(initial = null) {
        currentProfile()?.let { profile -> profile to read(profile) { it.blocked.list() } }
    }
    val (profile, blocked) = people ?: return
    if (blocked.isEmpty())
        EmptyState(stringResource(R.string.nobody_blocked), Modifier.padding(padding))
    else
        LazyColumn(Modifier.padding(padding)) {
            items(blocked, key = { it.person().hex() }) {
                ListItem(headlineContent = { Text(it.name(), maxLines = 1) },
                    supportingContent = { BlockingChoice(profile, it) },
                    trailingContent = { UnblockButton(profile, it.person(), it.name()) })
                HorizontalDivider()
            }
        }
}
