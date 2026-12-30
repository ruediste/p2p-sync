package io.github.ruediste.p2psync.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.github.ruediste.p2psync.contact.Contact
import com.github.ruediste.p2psync.identity.FullGuid
import com.github.ruediste.p2psync.identity.ProfileId
import com.github.ruediste.p2psync.proto.Contact.ContactProto
import io.github.ruediste.p2psync.R
import java.util.HexFormat

@Composable
fun ContactsScreen(padding: PaddingValues, navigation: NavController) {
    // null while reading, or if the data of the profile is not available yet
    val contacts by deviceValue<List<Contact>?>(initial = null) {
        currentProfile()?.let { profile -> if (device.hasProfileSyncUnit(profile)) read(profile) { it.contacts.list() } else null }
    }
    val available by deviceValue(initial = true) { currentProfile()?.let { device.hasProfileSyncUnit(it) } ?: false }
    Box(Modifier.padding(padding).fillMaxSize()) {
        val list = contacts
        if (!available)
            EmptyState(stringResource(R.string.data_unavailable))
        else if (list != null) {
            if (list.isEmpty())
                EmptyState(stringResource(R.string.no_contacts))
            LazyColumn(contentPadding = PaddingValues(bottom = 88.dp)) {
                items(list, key = { it.id().hex() }) { contact ->
                    val secondary = contact.data().email.ifEmpty { contact.data().phone }
                    ListItem(headlineContent = { Text(contact.displayName(), maxLines = 1) },
                        supportingContent = if (secondary.isEmpty() || secondary == contact.displayName()) null
                        else ({ Text(secondary, maxLines = 1) }),
                        modifier = Modifier.clickable { navigation.navigate("contact?id=${contact.id().hex()}") })
                    HorizontalDivider()
                }
            }
            ExtendedFloatingActionButton(onClick = { navigation.navigate("contact") },
                modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                // the text is not read by a screen reader
                icon = { Icon(painterResource(R.drawable.ic_add), stringResource(R.string.new_contact)) },
                text = { Text(stringResource(R.string.new_contact)) })
        }
    }
}

private fun texts(contact: ContactProto) = listOf(contact.firstName, contact.lastName, contact.email, contact.phone,
    if (contact.hasProfileId()) HexFormat.of().formatHex(contact.profileId.data.toByteArray()) else "", contact.notes)

/**
 * The form of a contact. Changes of other devices are shown immediately, but do not replace what has
 * been entered and not saved yet.
 *
 * @param id `null` for a new contact
 */
@Composable
fun ContactScreen(id: FullGuid?, navigation: NavController) {
    val ui = LocalUi.current
    val profile = remember { ui.currentProfile() }
    if (profile == null) {
        LaunchedEffect(Unit) { navigation.popBackStack() }
        return
    }
    val saver = listSaver<List<String>, String>({ it }, { it })
    var fields by rememberSaveable(stateSaver = saver) { mutableStateOf(texts(ContactProto.getDefaultInstance())) }
    // what the user has seen, to find out what has been entered since
    var shown by rememberSaveable(stateSaver = androidx.compose.runtime.saveable.Saver<ContactProto, ByteArray>(
        { it.toByteArray() }, { ContactProto.parseFrom(it) })) { mutableStateOf(ContactProto.getDefaultInstance()) }
    var deleted by rememberSaveable { mutableStateOf(false) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }

    val stored by deviceValue<Pair<Boolean, Contact?>>(id, initial = false to null) {
        true to id?.let { contact -> read(profile) { it.contacts.get(contact) } }
    }
    LaunchedEffect(stored) {
        val (loaded, contact) = stored
        if (id == null || !loaded || saving)
            return@LaunchedEffect
        if (contact == null) {
            if (fields == texts(shown)) navigation.popBackStack() else deleted = true
            return@LaunchedEffect
        }
        val before = texts(shown)
        val after = texts(contact.data())
        fields = fields.mapIndexed { index, entered -> if (entered == before[index]) after[index] else entered }
        shown = contact.data()
        deleted = false
    }

    fun save() {
        saving = true
        ui.run(R.string.save_failed, { navigation.popBackStack() }) {
            try {
                val values = ContactProto.newBuilder().setFirstName(fields[0]).setLastName(fields[1])
                    .setEmail(fields[2]).setPhone(fields[3]).setNotes(fields[5])
                val hex = fields[4].trim()
                if (hex.isNotEmpty())
                    values.setProfileId(parseProfileId(ui, hex).toProto())
                ui.modify(profile) {
                    if (id == null || deleted) it.contacts.create(values.build())
                    else it.contacts.update(id, shown, values.build())
                }
            } catch (e: Exception) {
                saving = false
                throw e
            }
        }
    }

    DetailScreen(stringResource(if (id == null) R.string.new_contact else R.string.contact), { navigation.popBackStack() },
        actions = {
            if (id != null && !deleted)
                ActionIcon(R.drawable.ic_delete, stringResource(R.string.delete), { confirmDelete = true })
        }) { padding ->
        ScrollColumn(padding) {
            if (deleted)
                Text(stringResource(R.string.contact_deleted), color = androidx.compose.material3.MaterialTheme.colorScheme.error)
            val labels = listOf(R.string.first_name, R.string.last_name, R.string.email, R.string.phone, R.string.profile_id,
                R.string.notes)
            labels.forEachIndexed { index, label ->
                OutlinedTextField(fields[index], { text -> fields = fields.toMutableList().also { it[index] = text } },
                    Modifier.fillMaxWidth().testTag("contact$index"), label = { Text(stringResource(label)) },
                    singleLine = index != 5, minLines = if (index == 5) 3 else 1,
                    keyboardOptions = KeyboardOptions(keyboardType = when (index) {
                        2 -> KeyboardType.Email
                        3 -> KeyboardType.Phone
                        else -> KeyboardType.Text
                    }),
                    supportingText = if (index == 4) ({ Text(stringResource(R.string.profile_id_help)) }) else null)
            }
            Button(onClick = { save() }, enabled = !saving) { Text(stringResource(R.string.save)) }
            val linked = stored.second?.profileId()
            if (linked != null)
                OutlinedButton(onClick = { navigation.navigate("compose?to=${linked.hex()}") }) {
                    Text(stringResource(R.string.send_message))
                }
        }
    }
    if (confirmDelete)
        ConfirmDialog(stringResource(R.string.delete_contact), stringResource(R.string.delete_everywhere),
            stringResource(R.string.delete), { confirmDelete = false }) {
            saving = true
            ui.run(R.string.delete_failed, { navigation.popBackStack() }) {
                ui.modify(profile) { if (it.contacts.get(id) != null) it.contacts.delete(id) }
            }
        }
}

/** @throws IllegalArgumentException with a text for the user */
fun parseProfileId(ui: Ui, text: String): ProfileId = try {
    ProfileId.fromBytes(HexFormat.of().parseHex(text.trim()))
} catch (e: IllegalArgumentException) {
    throw IllegalArgumentException(ui.text(R.string.invalid_profile_id, 2 * ProfileId.LENGTH))
}
