package io.github.ruediste.p2psync.ui

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.github.ruediste.p2psync.identity.FullGuid
import com.github.ruediste.p2psync.identity.ProfileId
import com.github.ruediste.p2psync.message.Draft.DraftAttachment
import com.github.ruediste.p2psync.message.Message.FileAttachment
import com.github.ruediste.p2psync.message.Message.InviteAttachment
import com.github.ruediste.p2psync.message.MessageKey
import com.github.ruediste.p2psync.message.SendResult
import io.github.ruediste.p2psync.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.HexFormat

/**
 * Edits a draft. It is stored regularly, and when leaving the form.
 *
 * Another device can change the draft in the meantime. The user is told in this case, and text which
 * has not been saved yet is never replaced:
 * - If the text was changed, the new one is shown, unless there is unsaved text. This replaces the
 *   other text when it is saved.
 * - If the draft was sent or deleted, the form is closed, unless there is unsaved text. This is kept
 *   as a new draft, without the attachments.
 * - A draft is not sent if such a change has not been shown yet.
 */
class ComposeModel(private val ui: Ui, private val saved: SavedStateHandle) : ViewModel() {
    private val profile: ProfileId? = ui.currentProfile()

    /** As entered: the name of a contact, or a profile id. */
    var recipient by mutableStateOf("")
    var text by mutableStateOf("")
    var attachments by mutableStateOf(emptyList<DraftAttachment>())
        private set
    var names by mutableStateOf(emptyMap<ProfileId, String>())
        private set

    /** What another device has done with the draft. */
    var notice by mutableStateOf<String?>(null)
        private set

    /** What is done at the moment. The form cannot be changed in the meantime. */
    var busy by mutableStateOf<String?>(null)
        private set
    var closed by mutableStateOf(false)
        private set
    var loaded by mutableStateOf(false)
        private set

    /** The following describe the draft when it was last read or saved. Guarded by the mutex. */
    private val mutex = Mutex()
    private var draftId: FullGuid? = saved.get<String>("draft")?.let(FullGuid::fromHex)
        set(value) {
            field = value
            // survives if the process is killed
            saved["draft"] = value?.hex()
        }
    private var savedText = ""
    private var savedRecipient: ProfileId? = null
    private var savedChangedAt = 0L

    init {
        val shared = shared
        Companion.shared = null
        viewModelScope.launch {
            if (profile == null || !withContext(Dispatchers.IO) { ui.device.hasProfileSyncUnit(profile) }) {
                closed = true
                return@launch
            }
            guarded { load() }
            if (closed)
                return@launch
            loaded = true
            if (shared != null) {
                text = shared.text
                if (shared.files.isNotEmpty())
                    attach(shared.files)
            }
            launch {
                while (true) {
                    delay(SAVE_INTERVAL_MILLIS)
                    save()
                }
            }
            ui.phone.version.collect {
                guarded {
                    names = withContext(Dispatchers.IO) { ui.names(profile) }
                    refresh()
                }
                delay(200)
            }
        }
    }

    /** Runs changes of the draft one after the other. */
    private suspend fun guarded(action: suspend () -> Unit): Boolean = mutex.withLock {
        try {
            action()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (ui.device.blockedBy() == null)
                ui.message(ui.text(R.string.save_failed) + ": " + (e.message ?: e.toString()))
            false
        }
    }

    private suspend fun load() {
        names = withContext(Dispatchers.IO) { ui.names(profile!!) }
        val id = draftId
        if (id == null) {
            val to = saved.get<String>("to")?.let { ProfileId.fromBytes(HexFormat.of().parseHex(it)) }
            recipient = to?.let(::describe).orEmpty()
            // only store the draft if anything else is entered
            savedRecipient = to
            return
        }
        val draft = withContext(Dispatchers.IO) { ui.read(profile!!) { it.messages.drafts.get(id) } }
        if (draft == null) {
            closed = true
            return
        }
        text = withContext(Dispatchers.IO) { ui.device.drafts.text(profile, id) }
        recipient = draft.recipient()?.let(::describe).orEmpty()
        attachments = draft.attachments()
        savedText = text
        savedRecipient = draft.recipient()
        savedChangedAt = draft.changedAtMillis()
    }

    private fun describe(id: ProfileId) = names[id]?.takeIf { name -> names.values.count { it == name } == 1 } ?: id.hex()

    /** @throws IllegalArgumentException with a text for the user */
    private fun enteredRecipient(): ProfileId {
        val entered = recipient.trim()
        require(entered.isNotEmpty()) { ui.text(R.string.enter_recipient) }
        val matches = names.filterValues { it == entered }.keys
        require(matches.size < 2) { ui.text(R.string.ambiguous_recipient, entered) }
        return matches.firstOrNull() ?: parseProfileId(ui, entered)
    }

    private fun validRecipient(): ProfileId? = try {
        enteredRecipient()
    } catch (e: IllegalArgumentException) {
        null
    }

    /** Stores the changes, creating the draft if necessary. */
    suspend fun save(): Boolean = guarded { store(force = false) }

    /** @param force whether to create the draft even if it is empty */
    private suspend fun store(force: Boolean) {
        if (!loaded || closed)
            return
        val to = validRecipient()
        val current = text
        val unchanged = current == savedText && to == savedRecipient
        if (if (draftId == null) !force && current.isBlank() else unchanged)
            return
        withContext(Dispatchers.IO) {
            val id = draftId
            try {
                if (id == null)
                    draftId = ui.device.drafts.create(profile, to, current)
                else
                    ui.device.drafts.update(profile, id, to, current)
            } catch (e: NoSuchElementException) {
                keepAsNewDraft()
                draftId = ui.device.drafts.create(profile, to, current)
            }
        }
        savedText = current
        savedRecipient = to
    }

    private fun keepAsNewDraft() {
        notice = ui.text(R.string.draft_removed_kept)
        draftId = null
        attachments = emptyList()
        savedText = ""
        savedRecipient = null
        savedChangedAt = 0
    }

    /** @return false if the user should have a look at the changes of another device first */
    private suspend fun refresh(): Boolean {
        val id = draftId ?: return true
        if (closed || busy == SENDING)
            return true
        val (draft, stored) = withContext(Dispatchers.IO) {
            val draft = ui.read(profile!!) { it.messages.drafts.get(id) }
            draft to if (draft != null && draft.changedAtMillis() != savedChangedAt) ui.device.drafts.text(profile, id) else null
        }
        if (draft == null) {
            if (text == savedText || text.isBlank()) {
                ui.message(ui.text(R.string.draft_removed))
                closed = true
            } else
                keepAsNewDraft()
            return false
        }
        attachments = draft.attachments()
        if (stored == null)
            return true
        savedChangedAt = draft.changedAtMillis()
        var unchanged = true
        if (stored != savedText && stored != text) {
            unchanged = false
            if (text == savedText) {
                text = stored
                notice = ui.text(R.string.draft_changed)
            } else
                notice = ui.text(R.string.draft_changed_too)
        }
        savedText = stored
        if (draft.recipient() != savedRecipient) {
            if (validRecipient() == savedRecipient)
                recipient = draft.recipient()?.let(::describe).orEmpty()
            savedRecipient = draft.recipient()
            unchanged = false
        }
        return unchanged
    }

    fun attach(files: List<Uri>) {
        if (busy != null || files.isEmpty())
            return
        busy = ui.text(R.string.copying)
        // continues if the user leaves the form
        ui.app.scope.launch(Dispatchers.Main) {
            guarded {
                store(force = true)
                withContext(Dispatchers.IO) { files.forEach { attach(draftId!!, it) } }
                refresh()
            }
            busy = null
        }
    }

    private fun attach(draft: FullGuid, uri: Uri) {
        val resolver = ui.app.contentResolver
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        var size: Long? = null
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst()) {
                it.getString(0)?.let { displayName -> name = displayName }
                if (!it.isNull(1))
                    size = it.getLong(1)
            }
        }
        val type = resolver.getType(uri)
        val unavailable = { IOException(ui.text(R.string.file_unavailable)) }
        // The length has to be known before. The one of the provider is not reliable, so check it.
        val length = resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: throw unavailable()
        if (length >= 0 && length == size) {
            (resolver.openInputStream(uri) ?: throw unavailable())
                .use { ui.device.drafts.addFile(profile, draft, name, type, it, length) }
            return
        }
        val temporary = File.createTempFile("attachment", null, ui.app.cacheDir)
        try {
            (resolver.openInputStream(uri) ?: throw unavailable())
                .use { input -> temporary.outputStream().use { input.copyTo(it) } }
            temporary.inputStream().use { ui.device.drafts.addFile(profile, draft, name, type, it, temporary.length()) }
        } finally {
            temporary.delete()
        }
    }

    fun remove(attachment: DraftAttachment) {
        val id = draftId ?: return
        ui.run(R.string.action_failed) { ui.modify(profile!!) { it.messages.drafts.removeAttachment(id, attachment.id()) } }
    }

    fun send() {
        if (busy != null)
            return
        ui.app.scope.launch(Dispatchers.Main) {
            mutex.withLock {
                try {
                    // another device could have changed or sent the draft right before
                    if (!refresh())
                        return@withLock
                    enteredRecipient()
                    if (text.isBlank() && attachments.isEmpty()) {
                        ui.message(ui.text(R.string.send_failed) + ": " + SendResult.Reason.EMPTY.text)
                        return@withLock
                    }
                    text = text.trim()
                    store(force = true)
                    busy = SENDING
                    val id = draftId!!
                    // reading large files takes a while
                    when (val result = withContext(Dispatchers.IO) { ui.device.messages.sendDraft(profile, id) }) {
                        is SendResult.Rejected ->
                            ui.message(ui.text(R.string.send_failed) + ": " + result.reason().text)
                        else -> {
                            closed = true
                            val pending = withContext(Dispatchers.IO) {
                                ui.read(profile!!) { it.messages.isPending(MessageKey(profile, id)) }
                            }
                            ui.message(ui.text(if (pending) R.string.put_into_outbox else R.string.delivered))
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (ui.device.blockedBy() == null)
                        ui.message(ui.text(R.string.send_failed) + ": " + (e.message ?: e.toString()))
                } finally {
                    busy = null
                }
            }
        }
    }

    fun delete() {
        ui.app.scope.launch(Dispatchers.Main) {
            guarded {
                closed = true
                val id = draftId
                if (id != null)
                    withContext(Dispatchers.IO) {
                        ui.modify(profile!!) { if (it.messages.drafts.get(id) != null) it.messages.drafts.delete(id) }
                    }
            }
        }
    }

    /** Leaves the form. A draft without content is deleted. */
    override fun onCleared() {
        if (closed || profile == null)
            return
        ui.app.scope.launch(Dispatchers.Main) {
            guarded {
                store(force = false)
                val id = draftId
                if (id != null && text.isBlank())
                    withContext(Dispatchers.IO) {
                        ui.modify(profile) { unit ->
                            val draft = unit.messages.drafts.get(id)
                            if (draft != null && draft.attachments().isEmpty())
                                unit.messages.drafts.delete(id)
                        }
                    }
            }
        }
    }

    companion object {
        private const val SAVE_INTERVAL_MILLIS = 15_000L
        const val SENDING = "sending"

        /** Used by the next form. */
        var shared: SharedContent? = null
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ComposeScreen(ui: Ui, onBack: () -> Unit) {
    val model = viewModel<ComposeModel>(factory = viewModelFactory {
        initializer { ComposeModel(ui, createSavedStateHandle()) }
    })
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(model.closed) { if (model.closed) onBack() }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { ui.app.scope.launch(Dispatchers.Main) { model.save() } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { model.attach(it) }
    val enabled = model.loaded && model.busy == null
    DetailScreen(stringResource(R.string.new_message), onBack, actions = {
        ActionIcon(R.drawable.ic_attach, stringResource(R.string.attach), { picker.launch(arrayOf("*/*")) }, enabled)
        ActionIcon(R.drawable.ic_delete, stringResource(R.string.delete_draft), { confirmDelete = true }, enabled)
        ActionIcon(R.drawable.ic_send, stringResource(R.string.send), { model.send() }, enabled)
    }) { padding ->
        ScrollColumn(padding) {
            model.busy?.let {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Muted(if (it == ComposeModel.SENDING) stringResource(R.string.sending) else it)
            }
            model.notice?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            var expanded by rememberSaveable { mutableStateOf(false) }
            val offered = model.names.values.filter { it.contains(model.recipient.trim(), ignoreCase = true) }.distinct()
                .takeIf { it != listOf(model.recipient.trim()) }.orEmpty() // the menu would catch the next tap
            ExposedDropdownMenuBox(expanded && enabled, { expanded = it }) {
                OutlinedTextField(model.recipient, { model.recipient = it; expanded = true },
                    Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryEditable).testTag("recipient"),
                    label = { Text(stringResource(R.string.recipient)) }, singleLine = true, enabled = enabled)
                if (offered.isNotEmpty())
                    ExposedDropdownMenu(expanded = expanded && enabled, onDismissRequest = { expanded = false }) {
                        for (name in offered.take(20))
                            DropdownMenuItem({ Text(name) }, { model.recipient = name; expanded = false })
                    }
            }
            OutlinedTextField(model.text, { model.text = it }, Modifier.fillMaxWidth().testTag("text"),
                label = { Text(stringResource(R.string.message)) }, minLines = 6, enabled = enabled)
            for (attachment in model.attachments)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val description = when (val content = attachment.content()) {
                        is FileAttachment -> "${content.name()} (${size(ui.app, content.size())})"
                        is InviteAttachment -> stringResource(R.string.invitation_to, content.invite().safeLabel())
                        else -> ""
                    }
                    Text(description, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    ActionIcon(R.drawable.ic_delete, stringResource(R.string.remove_attachment, description),
                        { model.remove(attachment) }, enabled)
                }
            OutlinedButton({ picker.launch(arrayOf("*/*")) }, enabled = enabled) { Text(stringResource(R.string.attach)) }
        }
    }
    if (confirmDelete)
        ConfirmDialog(stringResource(R.string.delete_draft), stringResource(R.string.delete_everywhere),
            stringResource(R.string.delete), { confirmDelete = false }) { model.delete() }
}
