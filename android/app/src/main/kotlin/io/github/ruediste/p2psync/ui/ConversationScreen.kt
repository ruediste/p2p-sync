package io.github.ruediste.p2psync.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavController
import com.github.ruediste.p2psync.contact.BlockedStore.Blocked
import com.github.ruediste.p2psync.contact.ContactCode
import com.github.ruediste.p2psync.folder.SharedFolderStore
import com.github.ruediste.p2psync.identity.ProfileId
import com.github.ruediste.p2psync.message.ConversationMessage
import com.github.ruediste.p2psync.message.ConversationMessage.State
import com.github.ruediste.p2psync.message.Message
import com.github.ruediste.p2psync.message.Message.FileAttachment
import com.github.ruediste.p2psync.message.Message.InviteAttachment
import com.github.ruediste.p2psync.message.Message.UnreadableAttachment
import com.github.ruediste.p2psync.message.MessageKey
import com.github.ruediste.p2psync.message.SendResult
import com.github.ruediste.p2psync.profile.PersonNames
import com.github.ruediste.p2psync.profile.PersonNames.Kind
import com.github.ruediste.p2psync.profile.PersonNames.PersonName
import com.github.ruediste.p2psync.sharing.SharedUnitInfo
import com.github.ruediste.p2psync.sharing.SharedUnitInvitation
import com.github.ruediste.p2psync.sharing.SharedUnitType
import io.github.ruediste.p2psync.R
import java.io.IOException
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private const val PAGE_SIZE = 30

/** More is only shown on request. */
private const val PREVIEW_BYTES = 4000
private const val MAX_SHOWN_TEXT_BYTES = 1024 * 1024

fun conversationRoute(person: ProfileId) = "conversation/${person.hex()}"

/** @param expanded whether the user has asked for the whole text */
private class ShownMessage(val message: ConversationMessage, val text: String, val isShortened: Boolean, val expanded: Boolean)

/** @param messages the latest first */
private class MessagesPage(val messages: List<ShownMessage>, val hasOlder: Boolean, val name: PersonName, val blocked: Blocked?)

private fun Ui.load(profile: ProfileId, person: ProfileId, before: ConversationMessage?, expanded: Set<MessageKey>) =
    read(profile) { unit ->
        // one more, to find out whether there is another page
        val messages = unit.messages.messages(person, before, PAGE_SIZE + 1)
        MessagesPage(messages.take(PAGE_SIZE).map {
            val isExpanded = it.key() in expanded
            val bytes = unit.messages.readContent(it.box(), it.key(), Message.TEXT_PART, 0,
                if (isExpanded) MAX_SHOWN_TEXT_BYTES else PREVIEW_BYTES)
            val isShortened = it.message().text().length() > bytes.size
            ShownMessage(it, String(bytes, StandardCharsets.UTF_8) + if (isShortened) "…" else "", isShortened, isExpanded)
        }, messages.size > PAGE_SIZE, PersonNames(unit).get(person), unit.blocked.get(person))
    }

/** The messages exchanged with a person, the latest at the bottom, and the field for writing another one. */
@Composable
fun ConversationScreen(person: ProfileId, navigation: NavController) {
    val ui = LocalUi.current
    val profile = remember { ui.currentProfile() }
    if (profile == null) {
        LaunchedEffect(Unit) { navigation.popBackStack() }
        return
    }
    val model = viewModel<DraftModel>(factory = viewModelFactory { initializer { DraftModel(ui, profile, person) } })
    // where the pages up to the shown one start, the latest page first. Only one page is loaded
    var starts by remember { mutableStateOf(listOf<ConversationMessage>()) }
    var expanded by remember { mutableStateOf(setOf<MessageKey>()) }
    val page by deviceValue<MessagesPage?>(starts, expanded, initial = null) {
        load(profile, person, starts.lastOrNull(), expanded)
    }
    LaunchedEffect(page) {
        val messages = page?.messages ?: return@LaunchedEffect
        if (messages.isEmpty() && starts.isNotEmpty())
            starts = starts.dropLast(1) // all messages of the page have been deleted
        val unread = messages.map { it.message }.filter { it.state() == State.UNREAD }
        if (unread.isNotEmpty())
            ui.run(R.string.action_failed) {
                ui.modify(profile) { unit -> unread.forEach { unit.messages.markRead(it.key()) } }
            }
    }
    DisposableEffect(Unit) {
        MainActivity.shownConversation = person
        onDispose {
            // the next conversation might have been opened already
            if (MainActivity.shownConversation == person)
                MainActivity.shownConversation = null
        }
    }
    val scroll = rememberLazyListState()
    LaunchedEffect(starts) { scroll.scrollToItem(0) }
    val latest = page?.messages?.firstOrNull()?.message?.key()
    LaunchedEffect(latest) {
        // the list keeps showing the same message if another one is added below, unless the user looks at the end
        if (scroll.firstVisibleItemIndex <= 1)
            scroll.animateScrollToItem(0)
    }

    val block = blockPerson(profile, person, page?.name?.name().orEmpty())
    DetailScreen(page?.name?.name()?.let { if (page?.name?.kind() == Kind.MYSELF) stringResource(R.string.myself) else it }
        .orEmpty(), { navigation.popBackStack() }, actions = {
            if (page != null && page?.blocked == null && page?.name?.kind() != Kind.MYSELF)
                TextButton(onClick = block) { Text(stringResource(R.string.block)) }
        }) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            val current = page
            if (current?.blocked != null)
                BlockedNotice(profile, current.blocked, current.name.name())
            if (current?.name?.kind() == Kind.NOT_IN_CONTACTS)
                NotInContacts(profile, person)
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), scroll, reverseLayout = true,
                contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (current == null)
                    return@LazyColumn
                if (starts.isNotEmpty())
                    item {
                        TextButton(onClick = { starts = starts.dropLast(1) }) { Text(stringResource(R.string.show_newer)) }
                    }
                items(current.messages, key = { it.message.key().sender().hex() + it.message.key().messageId().hex() }) {
                    MessageBubble(profile, it, current.name) { expanded = expanded + it.message.key() }
                }
                if (current.hasOlder)
                    item {
                        TextButton(onClick = { starts = starts + current.messages.last().message }) {
                            Text(stringResource(R.string.show_older))
                        }
                    }
                if (current.messages.isEmpty() && starts.isEmpty())
                    item { Muted(stringResource(R.string.no_messages)) }
            }
            DraftField(model)
        }
    }
}

@Composable
private fun NotInContacts(profile: ProfileId, person: ProfileId) {
    val ui = LocalUi.current
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Muted(stringResource(R.string.not_in_contacts_help), Modifier.weight(1f))
        OutlinedButton(onClick = {
            ui.run(R.string.save_failed, { ui.message(ui.text(R.string.contact_added)) }) {
                ui.modify(profile) { it.contacts.add(ContactCode(person, it.messages.sentName(person))) }
            }
        }) { Text(stringResource(R.string.add_to_contacts)) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MessageBubble(profile: ProfileId, shown: ShownMessage, name: PersonName, onExpand: () -> Unit) {
    val ui = LocalUi.current
    val message = shown.message
    var details by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth(), if (message.isOutgoing) Alignment.CenterEnd else Alignment.CenterStart) {
        Card(Modifier.widthIn(max = 480.dp).fillMaxWidth(0.88f), colors = CardDefaults.cardColors(
            if (message.isOutgoing) MaterialTheme.colorScheme.primaryContainer
            else MaterialTheme.colorScheme.surfaceContainerLow)) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (shown.text.isNotEmpty())
                    SelectionContainer { Text(shown.text) }
                if (shown.isShortened && !shown.expanded)
                    TextButton(onClick = onExpand) { Text(stringResource(R.string.show_whole_text)) }
                if (shown.isShortened && shown.expanded)
                    SaveButton(profile, message, Message.TEXT_PART, "message.txt", "text/plain")
                for (attachment in message.message().attachments())
                    when (attachment) {
                        is FileAttachment -> {
                            Text("${attachment.safeName()} (${size(ui.app, attachment.size())})")
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                SaveButton(profile, message, attachment.part(), attachment.safeName(), attachment.mediaType())
                                SaveToFolderButton(profile, message, attachment)
                            }
                        }
                        is InviteAttachment -> Invite(profile, attachment.invite(), name.name(), !message.isOutgoing)
                        is UnreadableAttachment -> Muted(unreadable(attachment))
                    }
                val time = shortTime(ui.app, message.timeMillis())
                val status = when {
                    message.state() == State.WAITING -> stringResource(R.string.status_waiting, time, name.name())
                    message.state() == State.NOT_DELIVERED ->
                        stringResource(R.string.status_not_delivered, time, name.name())
                    message.state() == State.DELIVERED && name.kind() != Kind.MYSELF ->
                        stringResource(R.string.status_delivered, time)
                    else -> time
                }
                Text(status, Modifier.clickable(onClickLabel = stringResource(R.string.message_details)) { details = true }
                    .padding(vertical = 4.dp).testTag("messageStatus"),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (message.state() == State.NOT_DELIVERED) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant)
                if (message.state() == State.NOT_DELIVERED)
                    SendAgainButton(profile, message, name.name())
            }
        }
    }
    if (details)
        MessageDetails(profile, message, name) { details = false }
}

@Composable
private fun SendAgainButton(profile: ProfileId, message: ConversationMessage, name: String) {
    val ui = LocalUi.current
    OutlinedButton(onClick = {
        ui.run(R.string.send_failed) {
            val text = when (val result = ui.device.messages.sendAgain(message.key())) {
                is SendResult.Rejected -> ui.text(R.string.send_failed) + ": " + result.reason().text
                is SendResult.Sent -> ui.sentStatus(profile, result.message().key(), name)
            }
            if (text != null)
                ui.app.scope.launch(Dispatchers.Main) { ui.message(text) }
        }
    }, Modifier.testTag("sendAgain")) { Text(stringResource(R.string.send_again)) }
}

/** What to tell the user after sending a message, `null` if it has been delivered. */
fun Ui.sentStatus(profile: ProfileId, message: MessageKey, name: String): String? =
    when (read(profile) { it.messages.outgoingState(message) }) {
        State.WAITING -> text(R.string.message_waiting, name)
        State.NOT_DELIVERED -> text(R.string.not_delivered, name)
        else -> null
    }

@Composable
private fun MessageDetails(profile: ProfileId, message: ConversationMessage, name: PersonName, onDismiss: () -> Unit) {
    val ui = LocalUi.current
    var confirmDelete by remember { mutableStateOf(false) }
    val written = dateTime(ui.app, message.message().sentAtMillis())
    if (!confirmDelete)
        AlertDialog(onDismissRequest = onDismiss, title = { Text(stringResource(R.string.message)) },
            text = {
                Text(when (message.state()!!) {
                    State.UNREAD, State.READ ->
                        stringResource(R.string.received_status, dateTime(ui.app, message.timeMillis()), written)
                    State.NOT_DELIVERED -> stringResource(R.string.not_delivered_status, written, name.name())
                    State.DELIVERED -> if (name.kind() == Kind.MYSELF) written else stringResource(R.string.sent_status, written)
                    State.WAITING -> {
                        val delivery = remember { ui.device.messageDelivery()?.status(message.message()) }
                        stringResource(R.string.pending_status, written) + if (delivery == null) "" else "\n\n" +
                                stringResource(R.string.delivery_error, delivery.lastError(),
                                    shortTime(ui.app, delivery.nextAttempt().toEpochMilli()))
                    }
                })
            },
            confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ok)) } },
            dismissButton = {
                TextButton(onClick = { confirmDelete = true }) {
                    Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                }
            })
    else
        ConfirmDialog(stringResource(R.string.delete_message),
            when {
                message.state() == State.WAITING -> stringResource(R.string.delete_pending)
                message.state() == State.NOT_DELIVERED -> stringResource(R.string.delete_not_delivered)
                name.kind() == Kind.MYSELF -> stringResource(R.string.delete_everywhere)
                else -> stringResource(R.string.delete_message_text, name.name())
            }, stringResource(R.string.delete), onDismiss) {
            ui.run(R.string.delete_failed) {
                ui.modify(profile) {
                    if (message.isOutgoing) it.messages.deleteOutgoingMessage(message.key().messageId())
                    else it.messages.deleteInboxMessage(message.key())
                }
            }
        }
}

@Composable
private fun SaveButton(profile: ProfileId, message: ConversationMessage, part: Int, name: String, mediaType: String) {
    val ui = LocalUi.current
    // the type was chosen by the sender
    val type = if (Regex("[\\w.+-]+/[\\w.+-]+").matches(mediaType)) mediaType else "application/octet-stream"
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(type)) { uri: Uri? ->
        if (uri != null)
            ui.run(R.string.save_failed, { ui.message(ui.text(R.string.saved, name)) }) {
                (ui.app.contentResolver.openOutputStream(uri, "wt") ?: throw IOException(ui.text(R.string.file_unavailable)))
                    .use { ui.device.messages.writeContent(profile, message.box(), message.key(), part, it) }
            }
    }
    OutlinedButton(onClick = { launcher.launch(name) }) { Text(stringResource(R.string.save)) }
}

/** Why an attachment cannot be shown. */
@Composable
private fun unreadable(attachment: UnreadableAttachment) =
    stringResource(if (attachment.outdated()) R.string.attachment_outdated else R.string.attachment_damaged)

@Composable
private fun SaveToFolderButton(profile: ProfileId, message: ConversationMessage, file: FileAttachment) {
    val ui = LocalUi.current
    var choosing by remember { mutableStateOf(false) }
    val folders by deviceValue(initial = emptyList<SharedUnitInfo>()) { device.folders.list(profile).filter { it.writable() } }
    if (folders.isEmpty())
        return
    OutlinedButton(onClick = { choosing = true }) { Text(stringResource(R.string.save_to_folder)) }
    if (choosing)
        AlertDialog(onDismissRequest = { choosing = false }, title = { Text(stringResource(R.string.save_to_folder)) },
            text = {
                LazyColumn {
                    items(folders) { folder ->
                        ListItem({ Text(folder.label()) }, Modifier.clickable {
                            choosing = false
                            ui.run(R.string.save_failed, { ui.message(ui.text(R.string.saved, file.safeName())) }) {
                                ui.device.folders.saveAttachment(profile, message.box(), message.key(), file, folder.id(),
                                    SharedFolderStore.ROOT)
                            }
                        })
                    }
                }
            },
            confirmButton = { TextButton(onClick = { choosing = false }) { Text(stringResource(R.string.cancel)) } })
}

/** @param initiallyAccepted until this has been read */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Invite(profile: ProfileId, invite: SharedUnitInvitation, person: String, received: Boolean,
    initiallyAccepted: Boolean = true) {
    val ui = LocalUi.current
    var confirm by remember { mutableStateOf(false) }
    var postponed by rememberSaveable { mutableStateOf(false) }
    val album = invite.type() == SharedUnitType.ALBUM
    Text(stringResource(if (received) { if (album) R.string.album_invitation_received else R.string.invitation_received }
        else if (album) R.string.album_invitation_sent else R.string.invitation_sent, person, invite.safeLabel(),
        invite.role().description(invite.type())), fontWeight = FontWeight.Bold)
    if (!received)
        return
    val accepted by deviceValue(initial = initiallyAccepted) { device.sharedUnits(invite.type()).isAccepted(profile, invite) }
    val replaces by deviceValue(initial = false) { device.sharedUnits(invite.type()).needsReplacementConfirmation(invite.folder()) }
    fun join() = ui.run(R.string.action_failed, { ui.message(ui.text(if (album) R.string.joining_album else R.string.joining_folder, invite.safeLabel())) }) {
        if (replaces)
            ui.device.sharedUnits(invite.type()).replaceCopy(invite.folder())
        ui.device.sharedUnits(invite.type()).accept(profile, invite)
        // accepting it means that the user wants to have the files here
        if (!album && ui.device.folders.isOnlySelected)
            ui.device.folders.select(invite.folder(), true)
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { if (replaces) confirm = true else join() }, enabled = !accepted) {
            Text(stringResource(if (accepted) R.string.joined else if (album) R.string.join_album else R.string.join_folder))
        }
        if (!accepted && !postponed)
            OutlinedButton(onClick = {
                postponed = true
                ui.run(R.string.action_failed) {
                    if (album)
                        ui.device.albums.postponeInvitation(profile, invite.folder())
                    ui.message(ui.text(if (album) R.string.join_album_later else R.string.join_later))
                }
            }) { Text(stringResource(R.string.not_now)) }
    }
    if (confirm)
        ConfirmDialog(stringResource(if (album) R.string.replace_album else R.string.replace_copy), stringResource(if (album) R.string.replace_album_text else R.string.replace_copy_text),
            stringResource(if (album) R.string.replace_album else R.string.replace_copy), { confirm = false }) { join() }
}

/** The field for writing a message, which contains the draft. */
@Composable
private fun DraftField(model: DraftModel) {
    val ui = LocalUi.current
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { ui.app.scope.launch(Dispatchers.Main) { model.save() } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { model.attach(it) }
    val enabled = model.loaded && model.busy == null
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp)) {
        model.busy?.let {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Muted(if (it == DraftModel.SENDING) stringResource(R.string.sending) else it)
        }
        model.notice?.let { Text(it, Modifier.padding(horizontal = 12.dp), color = MaterialTheme.colorScheme.error) }
        for (attachment in model.attachments)
            Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                val description = when (val content = attachment.content()) {
                    is FileAttachment -> "${content.name()} (${size(ui.app, content.size())})"
                    is InviteAttachment -> stringResource(if (content.invite().type() == SharedUnitType.ALBUM)
                        R.string.album_invitation_to else R.string.invitation_to, content.invite().safeLabel())
                    is UnreadableAttachment -> unreadable(content)
                    else -> ""
                }
                Text(description, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                ActionIcon(R.drawable.ic_delete, stringResource(R.string.remove_attachment, description),
                    { model.remove(attachment) }, enabled)
            }
        if (model.isStored)
            TextButton(onClick = { confirmDelete = true }, enabled = enabled) { Text(stringResource(R.string.delete_draft)) }
        Row(verticalAlignment = Alignment.Bottom) {
            ActionIcon(R.drawable.ic_attach, stringResource(R.string.attach), { picker.launch(arrayOf("*/*")) }, enabled)
            OutlinedTextField(model.text, { model.text = it }, Modifier.weight(1f).testTag("text"),
                placeholder = { Text(stringResource(R.string.message)) }, maxLines = 6, enabled = enabled)
            ActionIcon(R.drawable.ic_send, stringResource(R.string.send), { model.send() }, enabled)
        }
    }
    if (confirmDelete)
        ConfirmDialog(stringResource(R.string.delete_draft), stringResource(R.string.delete_everywhere),
            stringResource(R.string.delete), { confirmDelete = false }) { model.delete() }
}
