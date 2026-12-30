package io.github.ruediste.p2psync.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.github.ruediste.p2psync.folder.SharedFolderInfo
import com.github.ruediste.p2psync.folder.SharedFolderInvite
import com.github.ruediste.p2psync.folder.SharedFolderStore
import com.github.ruediste.p2psync.identity.ProfileId
import com.github.ruediste.p2psync.message.Message
import com.github.ruediste.p2psync.message.Message.Attachment
import com.github.ruediste.p2psync.message.Message.FileAttachment
import com.github.ruediste.p2psync.message.Message.InviteAttachment
import com.github.ruediste.p2psync.message.MessageBox
import com.github.ruediste.p2psync.message.MessageCursor
import com.github.ruediste.p2psync.message.MessageKey
import com.github.ruediste.p2psync.profile.ProfileSyncUnit
import io.github.ruediste.p2psync.R
import java.io.IOException
import java.nio.charset.StandardCharsets

/** The lists of messages. */
enum class Mailbox(val label: Int, val empty: Int) {
    INBOX(R.string.inbox, R.string.inbox_empty),
    DRAFTS(R.string.drafts, R.string.drafts_empty),
    OUTBOX(R.string.outbox, R.string.outbox_empty),
    SENT(R.string.sent, R.string.sent_empty);

    val messageBox get() = if (this == INBOX) MessageBox.INBOX else MessageBox.OUTGOING
}

/** A message or draft in a list. */
private class Entry(val key: MessageKey, val counterpart: ProfileId?, val snippet: String, val timeMillis: Long,
    val unread: Boolean)

private const val PAGE_SIZE = 50

private fun Ui.rows(unit: ProfileSyncUnit, box: Mailbox, before: MessageCursor?): List<Entry> {
    val limit = PAGE_SIZE + 1 // to find out whether there are more
    return when (box) {
        Mailbox.INBOX -> unit.messages.inbox(before, limit).map {
            Entry(it.message().key(), it.message().sender(), snippet(it.message()), it.receivedAtMillis(), !it.read())
        }
        Mailbox.DRAFTS -> unit.messages.drafts.list(before, limit).map { draft ->
            Entry(MessageKey(unit.owner, draft.id()), draft.recipient(),
                snippet(draft.textPreview(), draft.attachments().map { it.content() }), draft.changedAtMillis(), false)
        }
        Mailbox.OUTBOX -> unit.messages.outbox(before, limit).map {
            Entry(it.key(), it.recipient(), snippet(it), it.sentAtMillis(), false)
        }
        Mailbox.SENT -> unit.messages.sent(before, limit).map {
            Entry(it.message().key(), it.message().recipient(), snippet(it.message()), it.message().sentAtMillis(), false)
        }
    }
}

private fun Ui.snippet(message: Message) = snippet(message.textPreview(), message.attachments())

private fun Ui.snippet(preview: String, attachments: List<Attachment>): String {
    val line = preview.trim().lineSequence().firstOrNull().orEmpty()
    val first = when (val attachment = attachments.firstOrNull()) {
        null -> ""
        is FileAttachment -> "[${attachment.safeName()}${if (attachments.size > 1) ", …" else ""}]"
        else -> "[${text(R.string.invitation)}]"
    }
    return "$line $first".trim()
}

private class Page(val rows: List<Entry>, val hasOlder: Boolean, val names: Map<ProfileId, String>)

@Composable
fun MessagesScreen(padding: PaddingValues, navigation: NavController) {
    val ui = LocalUi.current
    var box by rememberSaveable { mutableStateOf(Mailbox.INBOX) }
    val profile by deviceValue<ProfileId?>(initial = null) { currentProfile() }
    val available by deviceValue(profile, initial = true) { profile?.let { device.hasProfileSyncUnit(it) } ?: true }
    // where the pages up to the shown one start, the latest page first. Only one page is loaded
    var starts by remember(box, profile) { mutableStateOf(listOf<MessageCursor>()) }
    val page by deviceValue<Page?>(box, profile, starts, initial = null) {
        val owner = profile ?: return@deviceValue null
        if (!device.hasProfileSyncUnit(owner))
            return@deviceValue null
        val rows = read(owner) { rows(it, box, starts.lastOrNull()) }
        Page(rows.take(PAGE_SIZE), rows.size > PAGE_SIZE, names(owner))
    }
    LaunchedEffect(page) {
        // all messages of the page have been removed
        if (page?.rows?.isEmpty() == true && starts.isNotEmpty())
            starts = starts.dropLast(1)
    }
    val scroll = rememberLazyListState()
    LaunchedEffect(starts, box) { scroll.scrollToItem(0) }

    Column(Modifier.padding(padding).fillMaxSize()) {
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (entry in Mailbox.entries)
                FilterChip(box == entry, { box = entry }, { Text(stringResource(entry.label)) })
        }
        if (!available) {
            EmptyState(stringResource(R.string.data_unavailable))
            return@Column
        }
        Box(Modifier.fillMaxSize()) {
            val current = page
            if (current != null && current.rows.isEmpty() && starts.isEmpty())
                EmptyState(stringResource(box.empty))
            LazyColumn(state = scroll, contentPadding = PaddingValues(bottom = 88.dp)) {
                if (current == null)
                    return@LazyColumn
                if (starts.isNotEmpty())
                    item { TextButton(onClick = { starts = starts.dropLast(1) }) { Text(stringResource(R.string.newer)) } }
                items(current.rows, key = { it.key.sender().hex() + it.key.messageId().hex() }) { row ->
                    MessageRow(row, current.names) {
                        navigation.navigate(if (box == Mailbox.DRAFTS) "compose?draft=${row.key.messageId().hex()}"
                            else "message/$box/${row.key.sender().hex()}/${row.key.messageId().hex()}")
                    }
                    HorizontalDivider()
                }
                if (current.hasOlder)
                    item {
                        TextButton(onClick = {
                            starts = starts + current.rows.last().let { MessageCursor(it.timeMillis, it.key) }
                        }) { Text(stringResource(R.string.older)) }
                    }
            }
            ExtendedFloatingActionButton(onClick = { navigation.navigate("compose") },
                modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                // the text is not read by a screen reader
                icon = { Icon(painterResource(R.drawable.ic_edit), stringResource(R.string.new_message)) },
                text = { Text(stringResource(R.string.new_message)) })
        }
    }
}

@Composable
private fun MessageRow(row: Entry, names: Map<ProfileId, String>, onClick: () -> Unit) {
    val ui = LocalUi.current
    val weight = if (row.unread) FontWeight.Bold else FontWeight.Normal
    val unread = stringResource(R.string.unread)
    ListItem(
        headlineContent = {
            Text(shortName(ui, names, row.counterpart), fontWeight = weight, maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        supportingContent = { Text(row.snippet, fontWeight = weight, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        trailingContent = {
            Text(shortTime(ui.app, row.timeMillis), fontWeight = weight,
                color = if (row.unread) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        },
        // the font is not read by a screen reader
        modifier = Modifier.clickable(onClick = onClick)
            .semantics { if (row.unread) stateDescription = unread })
}

private const val MAX_SHOWN_TEXT_BYTES = 1024 * 1024

private class ShownMessage(val message: Message, val status: String, val text: String, val textLength: Long,
    val names: Map<ProfileId, String>)

/** `null` if the message is not in the list anymore. */
private fun Ui.load(profile: ProfileId, box: Mailbox, key: MessageKey): ShownMessage? {
    val names = names(profile)
    val delivery = device.messageDelivery()
    return read(profile) { unit ->
        val messages = unit.messages
        if (!messages.contains(box.messageBox, key))
            return@read null
        val message: Message
        val status: String
        if (box == Mailbox.INBOX) {
            val received = unit.messages.inboxMessage(key) ?: return@read null
            message = received.message()
            status = text(R.string.received_status, dateTime(app, received.receivedAtMillis()),
                dateTime(app, message.sentAtMillis()))
        } else {
            message = messages.outgoing(key)
            status = if (messages.isPending(key)) text(R.string.pending_status, dateTime(app, message.sentAtMillis()))
                else text(R.string.sent_status, dateTime(app, message.sentAtMillis()))
        }
        val bytes = messages.readContent(box.messageBox, key, Message.TEXT_PART, 0, MAX_SHOWN_TEXT_BYTES)
        ShownMessage(message, status, String(bytes, StandardCharsets.UTF_8),
            messages.contentLength(box.messageBox, key, Message.TEXT_PART), names)
    }?.let { shown ->
        // must not be read while holding the device lock
        val pending = if (box != Mailbox.INBOX) delivery?.status(shown.message) else null
        if (pending == null) shown
        else ShownMessage(shown.message, shown.status + "\n" + text(R.string.delivery_error, pending.lastError(),
            shortTime(app, pending.nextAttempt().toEpochMilli())), shown.text, shown.textLength, shown.names)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MessageScreen(box: Mailbox, key: MessageKey, navigation: NavController) {
    val ui = LocalUi.current
    val profile = remember { ui.currentProfile() }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    val state by deviceValue<Pair<Boolean, ShownMessage?>>(key, initial = false to null) {
        true to profile?.let { load(it, box, key) }
    }
    val (loaded, shown) = state
    LaunchedEffect(loaded, shown == null) {
        if (loaded && shown == null)
            navigation.popBackStack() // deleted, possibly on another device
        else if (shown != null && box == Mailbox.INBOX)
            ui.run(R.string.action_failed) { ui.modify(profile!!) { it.messages.markRead(key) } }
    }
    val title = if (shown == null) "" else if (box == Mailbox.INBOX)
        stringResource(R.string.from, shortName(ui, shown.names, shown.message.sender()))
    else stringResource(R.string.to, shortName(ui, shown.names, shown.message.recipient()))
    DetailScreen(title, { navigation.popBackStack() }, actions = {
        ActionIcon(R.drawable.ic_delete, stringResource(R.string.delete), { confirmDelete = true })
    }) { padding ->
        if (shown == null || profile == null)
            return@DetailScreen
        ScrollColumn(padding) {
            Muted(shown.status)
            SelectionContainer { Text(shown.text) }
            if (shown.textLength > MAX_SHOWN_TEXT_BYTES)
                Section(stringResource(R.string.text_shortened, size(ui.app, shown.textLength))) {
                    SaveButton(profile, box, key, Message.TEXT_PART, "message.txt", "text/plain")
                }
            for (attachment in shown.message.attachments())
                when (attachment) {
                    is FileAttachment -> Section(attachment.safeName()) {
                        Muted(size(ui.app, attachment.size()))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SaveButton(profile, box, key, attachment.part(), attachment.safeName(), attachment.mediaType())
                            SaveToFolderButton(profile, box, key, attachment)
                        }
                    }
                    is InviteAttachment -> Invite(profile, attachment.invite(), box == Mailbox.INBOX)
                }
            Button(onClick = {
                navigation.navigate("compose?to=" +
                        (if (box == Mailbox.INBOX) shown.message.sender() else shown.message.recipient()).hex())
            }) { Text(stringResource(if (box == Mailbox.INBOX) R.string.reply else R.string.write_again)) }
        }
    }
    if (confirmDelete && profile != null)
        ConfirmDialog(stringResource(R.string.delete_message),
            stringResource(if (box == Mailbox.OUTBOX) R.string.delete_pending else R.string.delete_everywhere),
            stringResource(R.string.delete), { confirmDelete = false }) {
            // the screen is closed when the message has disappeared
            ui.run(R.string.delete_failed) {
                ui.modify(profile) {
                    if (box == Mailbox.INBOX) it.messages.deleteInboxMessage(key)
                    else it.messages.deleteOutgoingMessage(key.messageId())
                }
            }
        }
}

@Composable
private fun SaveButton(profile: ProfileId, box: Mailbox, key: MessageKey, part: Int, name: String, mediaType: String) {
    val ui = LocalUi.current
    // the type was chosen by the sender
    val type = if (Regex("[\\w.+-]+/[\\w.+-]+").matches(mediaType)) mediaType else "application/octet-stream"
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(type)) { uri: Uri? ->
        if (uri != null)
            ui.run(R.string.save_failed, { ui.message(ui.text(R.string.saved, name)) }) {
                (ui.app.contentResolver.openOutputStream(uri, "wt") ?: throw IOException(ui.text(R.string.file_unavailable)))
                    .use { ui.device.messages.writeContent(profile, box.messageBox, key, part, it) }
            }
    }
    OutlinedButton(onClick = { launcher.launch(name) }) { Text(stringResource(R.string.save)) }
}

@Composable
private fun SaveToFolderButton(profile: ProfileId, box: Mailbox, key: MessageKey, file: FileAttachment) {
    val ui = LocalUi.current
    var choosing by remember { mutableStateOf(false) }
    val folders by deviceValue(initial = emptyList<SharedFolderInfo>()) { device.folders.list(profile).filter { it.writable() } }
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
                                ui.device.folders.saveAttachment(profile, box.messageBox, key, file, folder.id(), SharedFolderStore.ROOT)
                            }
                        })
                    }
                }
            },
            confirmButton = { TextButton(onClick = { choosing = false }) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun Invite(profile: ProfileId, invite: SharedFolderInvite, received: Boolean) {
    val ui = LocalUi.current
    var confirm by remember { mutableStateOf(false) }
    val accepted by deviceValue(initial = true) { device.folders.isAccepted(profile, invite) }
    val replaces by deviceValue(initial = false) { device.folders.needsReplacementConfirmation(invite.folder()) }
    fun accept() = ui.run(R.string.action_failed, { ui.message(ui.text(R.string.joining_folder, invite.safeLabel())) }) {
        if (replaces)
            ui.device.folders.replaceCopy(invite.folder())
        ui.device.folders.accept(profile, invite)
        // accepting it means that the user wants to have the files here
        if (ui.device.folders.isOnlySelected)
            ui.device.folders.select(invite.folder(), true)
    }
    Section(stringResource(R.string.invitation_to, invite.safeLabel())) {
        Muted(roleName(ui, invite.role()))
        if (received)
            Button(onClick = { if (replaces) confirm = true else accept() }, enabled = !accepted) {
                Text(stringResource(if (accepted) R.string.accepted else R.string.accept))
            }
    }
    if (confirm)
        ConfirmDialog(stringResource(R.string.replace_copy), stringResource(R.string.replace_copy_text),
            stringResource(R.string.replace_copy), { confirm = false }) { accept() }
}
