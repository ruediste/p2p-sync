package io.github.ruediste.p2psync.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.navigation.NavController
import com.github.ruediste.p2psync.contact.PersonChoice
import com.github.ruediste.p2psync.contact.PersonChoice.Person
import com.github.ruediste.p2psync.identity.FullGuid
import com.github.ruediste.p2psync.sharing.SharedUnitRole
import com.github.ruediste.p2psync.sharing.SharedUnitType
import io.github.ruediste.p2psync.R

/** Asks who to invite to a folder or an album, and what this person can do. */
@Composable
fun InviteScreen(unit: FullGuid, type: SharedUnitType, navigation: NavController) {
    val ui = LocalUi.current
    val profile = remember { ui.currentProfile() } ?: return
    val people by deviceValue<List<Person>?>(unit, initial = null) {
        val members = device.sharedUnits(type).members(profile, unit).map { it.profile() }.toSet()
        read(profile) { PersonChoice.invitees(it, members) }
    }
    // the profile ID
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    DetailScreen(stringResource(R.string.invite_whom), { navigation.popBackStack() }) { padding ->
        PersonList(people, { it.profileId().hex() }, { it.name() }, stringResource(R.string.no_candidates),
            { navigation.navigate("addContact") }, Modifier.padding(padding)) { person ->
            ListItem({ Text(person.name(), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                Modifier.clickable { chosen = person.profileId().hex() })
        }
    }
    people?.find { it.profileId().hex() == chosen }?.let { person ->
        var role by rememberSaveable { mutableStateOf(SharedUnitRole.EDITOR) }
        AlertDialog(onDismissRequest = { chosen = null }, title = { Text(stringResource(R.string.invite_person, person.name())) },
            text = { RoleChoice(role, type) { role = it } },
            confirmButton = {
                TextButton(onClick = {
                    navigation.popBackStack()
                    ui.run(R.string.action_failed, { ui.message(ui.text(R.string.invited, person.name())) }) {
                        val units = ui.device.sharedUnits(type)
                        val label = units.list(profile).first { it.id() == unit }.label()
                        units.invite(profile, unit, person.profileId(), role, ui.text(
                            if (type == SharedUnitType.ALBUM) R.string.invite_album_text else R.string.invite_text, label))
                    }
                }) { Text(stringResource(R.string.invite)) }
            },
            dismissButton = { TextButton(onClick = { chosen = null }) { Text(stringResource(R.string.cancel)) } })
    }
}
