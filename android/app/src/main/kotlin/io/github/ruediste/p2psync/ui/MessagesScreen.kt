package io.github.ruediste.p2psync.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.ExtendedFloatingActionButton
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.github.ruediste.p2psync.contact.PersonChoice
import com.github.ruediste.p2psync.contact.PersonChoice.Person
import com.github.ruediste.p2psync.identity.ProfileId
import com.github.ruediste.p2psync.message.Conversation
import com.github.ruediste.p2psync.message.ConversationMessage.State
import com.github.ruediste.p2psync.message.Message.Attachment
import com.github.ruediste.p2psync.message.Message.FileAttachment
import com.github.ruediste.p2psync.message.Message.UnreadableAttachment
import com.github.ruediste.p2psync.profile.PersonNames
import com.github.ruediste.p2psync.status.Suggestion
import io.github.ruediste.p2psync.R

private const val PAGE_SIZE = 50

private class Row(val conversation: Conversation, val name: String, val snippet: String)

private class ConversationsPage(val rows: List<Row>, val hasOlder: Boolean)

private fun Ui.snippet(conversation: Conversation): String {
    val draft = conversation.draft()
    val latest = conversation.latest()
    if (draft != null && (latest == null || draft.changedAtMillis() >= latest.timeMillis()))
        return text(R.string.snippet_draft, snippet(draft.textPreview(), draft.attachments().map { it.content() }))
    val text = snippet(latest.message().textPreview(), latest.message().attachments())
    return when (latest.state()) {
        State.WAITING -> text(R.string.snippet_waiting, text)
        State.NOT_DELIVERED -> text(R.string.snippet_not_delivered, text)
        State.DELIVERED -> if (latest.message().toOneself()) text else text(R.string.snippet_sent, text)
        else -> text
    }
}

private fun Ui.snippet(preview: String, attachments: List<Attachment>): String {
    val line = preview.trim().lineSequence().firstOrNull().orEmpty()
    val first = when (val attachment = attachments.firstOrNull()) {
        null -> ""
        is FileAttachment -> "[${attachment.safeName()}${if (attachments.size > 1) ", …" else ""}]"
        is UnreadableAttachment -> "[${text(R.string.attachment)}]"
        else -> "[${text(R.string.invitation)}]"
    }
    return "$line $first".trim()
}

/** The start screen: the conversations, the latest one first. */
@Composable
fun MessagesScreen(padding: PaddingValues, navigation: NavController) {
    val profile by deviceValue<ProfileId?>(initial = null) { currentProfile() }
    val available by deviceValue(profile, initial = true) { profile?.let { device.hasProfileSyncUnit(it) } ?: true }
    // where the pages up to the shown one start, the latest page first. Only one page is loaded
    var starts by remember(profile) { mutableStateOf(listOf<Conversation>()) }
    val page by deviceValue<ConversationsPage?>(profile, starts, initial = null) {
        val owner = profile ?: return@deviceValue null
        if (!device.hasProfileSyncUnit(owner))
            return@deviceValue null
        read(owner) { unit ->
            val names = PersonNames(unit)
            // one more, to find out whether there is another page
            val rows = unit.messages.conversations(starts.lastOrNull(), PAGE_SIZE + 1)
                .map { Row(it, describe(names.get(it.person())), snippet(it)) }
            ConversationsPage(rows.take(PAGE_SIZE), rows.size > PAGE_SIZE)
        }
    }
    val suggestions by deviceValue(profile, initial = emptyList<Suggestion>()) {
        profile?.let { device.suggestions.suggestions(it) }.orEmpty()
    }
    LaunchedEffect(page) {
        // all conversations of the page have moved to an earlier one
        if (page?.rows?.isEmpty() == true && starts.isNotEmpty())
            starts = starts.dropLast(1)
    }
    val scroll = rememberLazyListState()
    LaunchedEffect(starts) { scroll.scrollToItem(0) }

    Column(Modifier.padding(padding).fillMaxSize()) {
        if (!available) {
            EmptyState(stringResource(R.string.data_unavailable))
            return@Column
        }
        Box(Modifier.fillMaxSize()) {
            val current = page
            LazyColumn(state = scroll, contentPadding = PaddingValues(bottom = 88.dp)) {
                if (current == null)
                    return@LazyColumn
                if (suggestions.isNotEmpty() && starts.isEmpty())
                    item { NextSteps(suggestions, navigation) }
                if (starts.isNotEmpty())
                    item { TextButton(onClick = { starts = starts.dropLast(1) }) { Text(stringResource(R.string.newer)) } }
                items(current.rows, key = { it.conversation.person().hex() }) { row ->
                    ConversationRow(row) { navigation.navigate(conversationRoute(row.conversation.person())) }
                    HorizontalDivider()
                }
                if (current.hasOlder)
                    item {
                        TextButton(onClick = { starts = starts + current.rows.last().conversation }) {
                            Text(stringResource(R.string.older))
                        }
                    }
            }
            ExtendedFloatingActionButton(onClick = { navigation.navigate("newMessage") },
                modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                // the text is not read by a screen reader
                icon = { Icon(painterResource(R.drawable.ic_edit), stringResource(R.string.new_message)) },
                text = { Text(stringResource(R.string.new_message)) })
        }
    }
}

/** What has not been done yet, until the user hides it. */
@Composable
private fun NextSteps(suggestions: List<Suggestion>, navigation: NavController) = Box(Modifier.padding(16.dp)) {
    val ui = LocalUi.current
    Section(stringResource(R.string.next_steps)) {
        for (suggestion in suggestions) {
            val open = {
                when (suggestion) {
                    Suggestion.ADD_DEVICE -> navigation.navigate("addDevice")
                    Suggestion.ADD_CONTACT -> navigation.navigate("addContact")
                    Suggestion.WRITE_MESSAGE -> navigation.navigate("newMessage")
                    Suggestion.ADD_FOLDER -> navigation.openTab("folders")
                    Suggestion.BACK_UP_PHOTOS -> navigation.navigate("photoBackup")
                }
            }
            Text(stringResource(when (suggestion) {
                Suggestion.ADD_DEVICE -> R.string.next_steps_device
                Suggestion.ADD_CONTACT -> R.string.next_steps_contact
                Suggestion.WRITE_MESSAGE -> R.string.next_steps_message
                Suggestion.ADD_FOLDER -> R.string.next_steps_folder
                Suggestion.BACK_UP_PHOTOS -> R.string.next_steps_photos
            }))
            val action: @Composable RowScope.() -> Unit = {
                Text(stringResource(when (suggestion) {
                    Suggestion.ADD_DEVICE -> R.string.add_device
                    Suggestion.ADD_CONTACT -> R.string.add_contact
                    Suggestion.WRITE_MESSAGE -> R.string.write_message
                    Suggestion.ADD_FOLDER -> R.string.show_folders
                    Suggestion.BACK_UP_PHOTOS -> R.string.back_up_photos
                }))
            }
            val modifier = Modifier.testTag("suggestion-$suggestion")
            if (suggestion == suggestions.first())
                Button(open, modifier, content = action)
            else
                OutlinedButton(open, modifier, content = action)
        }
        TextButton(onClick = {
            ui.run(R.string.action_failed) { ui.currentProfile()?.let { ui.device.suggestions.hide(it) } }
        }) { Text(stringResource(R.string.hide_suggestions)) }
    }
}

@Composable
private fun ConversationRow(row: Row, onClick: () -> Unit) {
    val ui = LocalUi.current
    val count = row.conversation.unreadCount()
    val weight = if (count > 0) FontWeight.Bold else FontWeight.Normal
    val unread = stringResource(R.string.unread)
    ListItem(
        headlineContent = { Text(row.name, fontWeight = weight, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = { Text(row.snippet, fontWeight = weight, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        trailingContent = {
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(shortTime(ui.app, row.conversation.latestMillis()), fontWeight = weight,
                    color = if (count > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                if (count > 0)
                    Badge(containerColor = MaterialTheme.colorScheme.primary) { Text("$count") }
            }
        },
        // the font is not read by a screen reader
        modifier = Modifier.clickable(onClick = onClick).testTag("conversation")
            .semantics { if (count > 0) stateDescription = unread })
}

/** Asks who to write to. */
@Composable
fun NewMessageScreen(navigation: NavController, onChosen: (ProfileId) -> Unit) {
    val people by deviceValue<List<Person>?>(initial = null) {
        val profile = currentProfile()
        if (profile == null || !device.hasProfileSyncUnit(profile))
            return@deviceValue null
        read(profile) { PersonChoice.recipients(it, text(R.string.myself_notes)) }
    }
    DetailScreen(stringResource(R.string.write_to), { navigation.popBackStack() }) { padding ->
        PersonList(people, { it.profileId().hex() }, { it.name() }, "",
            { navigation.navigate("addContact") }, Modifier.padding(padding), footer = {
            item { Muted(stringResource(R.string.write_to_help), Modifier.padding(16.dp)) }
        }) { person ->
            ListItem({ Text(person.name(), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                Modifier.clickable { onChosen(person.profileId()) })
        }
    }
}
