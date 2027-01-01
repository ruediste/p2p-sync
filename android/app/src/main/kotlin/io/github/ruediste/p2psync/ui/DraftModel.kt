package io.github.ruediste.p2psync.ui

import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.ruediste.p2psync.identity.FullGuid
import com.github.ruediste.p2psync.identity.ProfileId
import com.github.ruediste.p2psync.message.Draft
import com.github.ruediste.p2psync.message.Draft.DraftAttachment
import com.github.ruediste.p2psync.message.MessageKey
import com.github.ruediste.p2psync.message.SendResult
import com.github.ruediste.p2psync.profile.PersonNames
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

/**
 * Edits the draft for a person, in the input field of the conversation. It is stored regularly, and
 * when leaving the conversation.
 *
 * Another device can change the draft in the meantime. The user is told in this case, and text which
 * has not been saved yet is never replaced:
 * - If the text was changed, the new one is shown, unless there is unsaved text. This replaces the
 *   other text when it is saved.
 * - If the draft was sent or deleted, the field is cleared, unless there is unsaved text. This is kept
 *   as a new draft, without the attachments.
 * - A draft is not sent if such a change has not been shown yet.
 */
class DraftModel(private val ui: Ui, private val profile: ProfileId, private val person: ProfileId) : ViewModel() {
    var text by mutableStateOf("")
    var attachments by mutableStateOf(emptyList<DraftAttachment>())
        private set

    /** Whether there is anything to delete. */
    var isStored by mutableStateOf(false)
        private set

    /** What another device has done with the draft. */
    var notice by mutableStateOf<String?>(null)
        private set

    /** What is done at the moment. The draft cannot be changed in the meantime. */
    var busy by mutableStateOf<String?>(null)
        private set
    var loaded by mutableStateOf(false)
        private set

    /** The following describe the draft when it was last read or saved. Guarded by the mutex. */
    private val mutex = Mutex()
    private var draftId: FullGuid? = null
        set(value) {
            field = value
            isStored = value != null
        }
    private var savedText = ""
    private var savedChangedAt = 0L

    init {
        val shared = shared
        Companion.shared = null
        viewModelScope.launch {
            loaded = guarded { showLatest() }
            if (!loaded)
                return@launch
            if (shared != null) {
                text = listOf(text, shared.text).filter { it.isNotBlank() }.joinToString("\n")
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
                guarded { refresh() }
                delay(200)
            }
        }
    }

    /** Runs changes of the draft one after the other. */
    private suspend fun guarded(failure: Int = R.string.save_failed, action: suspend () -> Unit): Boolean = mutex.withLock {
        try {
            action()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (ui.device.blockedBy() == null)
                ui.message(ui.text(failure) + ": " + (e.message ?: e.toString()))
            false
        }
    }

    private suspend fun showLatest() {
        val (draft, stored) = withContext(Dispatchers.IO) {
            val draft: Draft? = ui.read(profile) { it.messages.drafts.latest(person) }
            draft to draft?.let { ui.device.drafts.text(profile, it.id()) }.orEmpty()
        }
        if (draft == null)
            return
        draftId = draft.id()
        text = stored
        savedText = stored
        savedChangedAt = draft.changedAtMillis()
        attachments = draft.attachments()
    }

    private fun clear() {
        draftId = null
        text = ""
        savedText = ""
        savedChangedAt = 0
        attachments = emptyList()
        notice = null
    }

    /** Stores the changes, creating the draft if necessary. */
    suspend fun save(): Boolean = guarded { store(force = false) }

    /** @param force whether to create the draft even if it is empty */
    private suspend fun store(force: Boolean) {
        if (!loaded)
            return
        val current = text
        if (if (draftId == null) !force && current.isBlank() else current == savedText)
            return
        withContext(Dispatchers.IO) {
            val id = draftId
            try {
                if (id == null)
                    draftId = ui.device.drafts.create(profile, person, current)
                else
                    ui.device.drafts.update(profile, id, current)
            } catch (e: NoSuchElementException) {
                keepAsNewDraft()
                draftId = ui.device.drafts.create(profile, person, current)
            }
        }
        savedText = current
    }

    private fun keepAsNewDraft() {
        notice = ui.text(R.string.draft_removed_kept)
        draftId = null
        attachments = emptyList()
        savedText = ""
        savedChangedAt = 0
    }

    /** @return false if the user should have a look at the changes of another device first */
    private suspend fun refresh(): Boolean {
        if (busy == SENDING)
            return true
        val id = draftId
        if (id == null) {
            if (text.isBlank())
                showLatest()
            return draftId == null
        }
        val (draft, stored) = withContext(Dispatchers.IO) {
            val draft = ui.read(profile) { it.messages.drafts.get(id) }
            draft to if (draft != null && draft.changedAtMillis() != savedChangedAt) ui.device.drafts.text(profile, id) else null
        }
        if (draft == null) {
            if (text == savedText || text.isBlank()) {
                clear()
                ui.message(ui.text(R.string.draft_removed))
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
        ui.run(R.string.action_failed) { ui.modify(profile) { it.messages.drafts.removeAttachment(id, attachment.id()) } }
    }

    fun send() {
        if (busy != null)
            return
        ui.app.scope.launch(Dispatchers.Main) {
            guarded(R.string.send_failed) {
                try {
                    // another device could have changed or sent the draft right before
                    if (!refresh())
                        return@guarded
                    if (text.isBlank() && attachments.isEmpty()) {
                        ui.message(ui.text(R.string.send_failed) + ": " + SendResult.Reason.EMPTY.text)
                        return@guarded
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
                            clear()
                            withContext(Dispatchers.IO) {
                                val name = ui.read(profile) { PersonNames(it).get(person).name() }
                                ui.sentStatus(profile, MessageKey(profile, id), name)
                            }?.let { ui.message(it) }
                        }
                    }
                } finally {
                    busy = null
                }
            }
        }
    }

    fun delete() {
        ui.app.scope.launch(Dispatchers.Main) {
            guarded(R.string.delete_failed) {
                val id = draftId
                clear()
                if (id != null)
                    withContext(Dispatchers.IO) {
                        ui.modify(profile) { if (it.messages.drafts.get(id) != null) it.messages.drafts.delete(id) }
                    }
            }
        }
    }

    /** Leaves the conversation. A draft without content is deleted. */
    override fun onCleared() {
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

        /** Used by the conversation opened next. */
        var shared: SharedContent? = null
    }
}
