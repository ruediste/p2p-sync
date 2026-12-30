package io.github.ruediste.p2psync.platform

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import android.webkit.MimeTypeMap
import com.github.ruediste.p2psync.filesystem.VirtualFileSystemException
import com.github.ruediste.p2psync.folder.SharedFolderAccessAppCtrl
import com.github.ruediste.p2psync.folder.SharedFolderEntry
import com.github.ruediste.p2psync.folder.SharedFolderStore
import com.github.ruediste.p2psync.folder.SharedFolderSyncUnit
import com.github.ruediste.p2psync.identity.FullGuid
import com.github.ruediste.p2psync.identity.ProfileId
import io.github.ruediste.p2psync.BuildConfig
import io.github.ruediste.p2psync.P2pSyncApp
import io.github.ruediste.p2psync.PhoneDevice
import io.github.ruediste.p2psync.R
import io.github.ruediste.p2psync.modifying
import io.github.ruediste.p2psync.reading
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap

/**
 * Shows the downloaded folders in the file picker of Android, so other apps can use the files.
 * Each folder of each profile is a root. The files are read and written directly, without copying
 * them.
 */
class SharedFolderDocumentsProvider : DocumentsProvider() {
    /** Consists of ids only, so it remains the same when a file is renamed or moved. */
    data class DocumentId(val profile: ProfileId, val folder: FullGuid, val entry: FullGuid) {
        override fun toString() = "${profile.hex()}:${folder.hex()}:${entry.hex()}"

        companion object {
            fun parse(text: String): DocumentId = try {
                val parts = text.split(':')
                DocumentId(ProfileId.fromBytes(HexFormat.of().parseHex(parts[0])), FullGuid.fromHex(parts[1]),
                    FullGuid.fromHex(parts[2]))
            } catch (e: RuntimeException) {
                throw FileNotFoundException("Invalid document id")
            }
        }
    }

    private val app get() = P2pSyncApp.of(context!!)

    private fun phone(): PhoneDevice = app.awaitDeviceBlocking() ?: throw FileNotFoundException("The device is not available")

    override fun onCreate() = true

    /** Reads from a folder if the profile has access to it. */
    private fun <T> read(id: DocumentId, block: (SharedFolderSyncUnit) -> T): T {
        val device = phone().device
        return device.reading {
            val unit = device.findFolder(id.folder)
            if (unit == null || !unit.canRead(id.profile))
                throw FileNotFoundException("The folder is not available")
            block(unit)
        }
    }

    private fun entry(unit: SharedFolderSyncUnit, id: FullGuid): SharedFolderEntry =
        unit.files.get(id) ?: throw FileNotFoundException("The file does not exist anymore")

    // ---- queries ----

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: ROOT_COLUMNS)
        val device = app.awaitDeviceBlocking()?.device ?: return result
        if (device.blockedBy() != null)
            return result
        val free = device.databaseFile().toFile().usableSpace
        for (profile in device.localProfiles()) {
            for (folder in device.folders.list(profile.id()).filter { it.readable() }) {
                val id = DocumentId(profile.id(), folder.id(), SharedFolderStore.ROOT).toString()
                result.newRow()
                    .add(Root.COLUMN_ROOT_ID, id)
                    .add(Root.COLUMN_DOCUMENT_ID, id)
                    .add(Root.COLUMN_TITLE, folder.label())
                    .add(Root.COLUMN_SUMMARY, app.getString(R.string.root_summary, profile.config().profileName))
                    .add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
                    .add(Root.COLUMN_AVAILABLE_BYTES, free)
                    .add(Root.COLUMN_MIME_TYPES, "*/*")
                    .add(Root.COLUMN_FLAGS, Root.FLAG_LOCAL_ONLY or Root.FLAG_SUPPORTS_IS_CHILD
                        or (if (folder.writable()) Root.FLAG_SUPPORTS_CREATE else 0))
            }
        }
        return result
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val id = DocumentId.parse(documentId)
        val result = MatrixCursor(projection ?: DOCUMENT_COLUMNS)
        read(id) { unit ->
            val label = if (id.entry == SharedFolderStore.ROOT) rootLabel(id) else null
            addRow(result, id, unit, entry(unit, id.entry), label)
        }
        return result
    }

    private fun rootLabel(id: DocumentId): String =
        phone().device.findProfileSyncUnit(id.profile)?.folders?.get(id.folder)?.label() ?: app.getString(R.string.app_name)

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?):
            Cursor {
        val parent = DocumentId.parse(parentDocumentId)
        val result = MatrixCursor(projection ?: DOCUMENT_COLUMNS)
        var hash = 0
        var last = -1L
        while (true) {
            // the lock is released in between
            val page = read(parent) { unit ->
                if (!entry(unit, parent.entry).directory())
                    throw FileNotFoundException("Not a directory")
                unit.files.list(parent.entry, last, PAGE_SIZE).also { entries ->
                    entries.forEach { addRow(result, parent.copy(entry = it.id()), unit, it, null) }
                }
            }
            if (page.isEmpty())
                break
            hash = 31 * hash + page.hashCode()
            last = page.last().index()
        }
        shown[parentDocumentId] = hash
        result.setNotificationUri(context!!.contentResolver, childrenUri(parentDocumentId))
        return result
    }

    /** Has to be called while holding the device lock. */
    private fun addRow(cursor: MatrixCursor, id: DocumentId, unit: SharedFolderSyncUnit, entry: SharedFolderEntry, label: String?) {
        // a file which was just closed by another app could not have been recorded yet
        val attributes = phone().folderAccess.files.attributes(id.profile, unit, entry)
        val writable = unit.canWrite(id.profile)
        val isRoot = id.entry == SharedFolderStore.ROOT
        var flags = 0
        if (writable) {
            if (entry.directory())
                flags = flags or Document.FLAG_DIR_SUPPORTS_CREATE
            else
                flags = flags or Document.FLAG_SUPPORTS_WRITE
            if (!isRoot)
                flags = flags or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME or
                        Document.FLAG_SUPPORTS_MOVE
        }
        cursor.newRow()
            .add(Document.COLUMN_DOCUMENT_ID, id.toString())
            .add(Document.COLUMN_DISPLAY_NAME, label ?: entry.name())
            .add(Document.COLUMN_MIME_TYPE, if (entry.directory()) Document.MIME_TYPE_DIR else mimeType(entry.name()))
            .add(Document.COLUMN_SIZE, if (entry.directory()) null else attributes.size())
            .add(Document.COLUMN_LAST_MODIFIED, attributes.modificationNanos() / 1_000_000)
            .add(Document.COLUMN_FLAGS, flags)
    }

    override fun getDocumentType(documentId: String): String {
        val id = DocumentId.parse(documentId)
        val entry = read(id) { entry(it, id.entry) }
        return if (entry.directory()) Document.MIME_TYPE_DIR else mimeType(entry.name())
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean = try {
        val parent = DocumentId.parse(parentDocumentId)
        val id = DocumentId.parse(documentId)
        parent.profile == id.profile && parent.folder == id.folder && read(id) { unit ->
            var current = entry(unit, id.entry)
            while (current.id() != parent.entry && current.id() != SharedFolderStore.ROOT)
                current = entry(unit, current.parent())
            current.id() == parent.entry
        }
    } catch (e: FileNotFoundException) {
        false
    }

    // ---- changes ----

    /** Changes a folder. The rules of the folder are checked by the core. */
    private fun <T> change(id: DocumentId, block: (SharedFolderSyncUnit) -> T): T {
        val device = phone().device
        try {
            return device.modifying {
                val unit = device.findFolder(id.folder)
                if (unit == null || !unit.canWrite(id.profile))
                    throw NoSuchElementException("The folder cannot be changed")
                block(unit)
            }
        } catch (e: NoSuchElementException) {
            throw FileNotFoundException(e.message)
        } catch (e: IllegalArgumentException) {
            throw FileNotFoundException(e.message)
        }
    }

    private fun uniqueName(unit: SharedFolderSyncUnit, directory: FullGuid, name: String): String {
        if (unit.files.lookup(directory, name) == null)
            return name
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        return generateSequence(1) { it + 1 }.map { "${name.substring(0, dot)} ($it)${name.substring(dot)}" }
            .first { unit.files.lookup(directory, it) == null }
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val parent = DocumentId.parse(parentDocumentId)
        val name = displayName.replace('/', '_')
        val id = change(parent) { unit ->
            val unique = uniqueName(unit, parent.entry, name)
            if (mimeType == Document.MIME_TYPE_DIR) unit.files.createDirectory(parent.profile, parent.entry, unique)
            else unit.files.createFile(parent.profile, parent.entry, unique, false, null, null, null)
        }
        return parent.copy(entry = id).toString()
    }

    /** @return `null`, as the id does not change */
    override fun renameDocument(documentId: String, displayName: String): String? {
        val id = DocumentId.parse(documentId)
        change(id) { unit ->
            val entry = entry(unit, id.entry)
            if (entry.name() != displayName) {
                if (unit.files.lookup(entry.parent(), displayName) != null)
                    throw IllegalArgumentException("The name is used already")
                unit.files.move(id.profile, id.entry, entry.parent(), displayName)
            }
        }
        return null
    }

    override fun moveDocument(sourceDocumentId: String, sourceParentDocumentId: String, targetParentDocumentId: String):
            String {
        val id = DocumentId.parse(sourceDocumentId)
        val target = DocumentId.parse(targetParentDocumentId)
        if (target.folder != id.folder || target.profile != id.profile)
            throw UnsupportedOperationException("Files can only be moved within a folder")
        change(id) { unit ->
            unit.files.move(id.profile, id.entry, target.entry, uniqueName(unit, target.entry, entry(unit, id.entry).name()))
        }
        return sourceDocumentId
    }

    override fun deleteDocument(documentId: String) {
        val id = DocumentId.parse(documentId)
        change(id) { it.files.delete(id.profile, id.entry) }
        revokeDocumentPermission(documentId)
    }

    override fun removeDocument(documentId: String, parentDocumentId: String) = deleteDocument(documentId)

    // ---- content ----

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        val id = DocumentId.parse(documentId)
        val write = mode.contains('w')
        val access = phone().folderAccess
        val handle = try {
            access.files.open(id.profile, id.folder, id.entry, write, mode == "w" || mode.contains('t'))
        } catch (e: VirtualFileSystemException) {
            throw FileNotFoundException("The file cannot be opened: ${e.error}")
        }
        access.opened()
        // each file has its own thread, so a slow one does not delay the others
        val thread = HandlerThread("document").apply { start() }
        try {
            return context!!.getSystemService(StorageManager::class.java).openProxyFileDescriptor(
                ParcelFileDescriptor.parseMode(mode) and
                        (ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE).inv(),
                OpenDocument(access, handle, thread), Handler(thread.looper))
        } catch (e: Exception) {
            access.files.release(handle)
            thread.quitSafely()
            throw e
        }
    }

    private class OpenDocument(private val access: SharedFolderAccessAppCtrl, private val handle: Long,
        private val thread: HandlerThread) : ProxyFileDescriptorCallback() {

        private fun <T> io(name: String, block: () -> T): T = try {
            block()
        } catch (e: VirtualFileSystemException) {
            throw ErrnoException(name, e.error.code)
        } catch (e: RuntimeException) {
            Log.w(P2pSyncApp.TAG, "Accessing a file failed", e)
            throw ErrnoException(name, OsConstants.EIO)
        }

        override fun onGetSize() = io("size") { access.files.attributes(handle).size() }

        override fun onRead(offset: Long, size: Int, data: ByteArray) = io("read") {
            // can return less than requested only at the end of the file
            val read = access.files.read(handle, offset, size)
            read.copyInto(data)
            read.size
        }

        override fun onWrite(offset: Long, size: Int, data: ByteArray) = io("write") {
            access.files.write(handle, offset, ByteBuffer.wrap(data, 0, size))
            size
        }

        override fun onFsync() = io("fsync") { access.files.flush(handle) }

        override fun onRelease() {
            try {
                access.files.release(handle)
            } catch (e: RuntimeException) {
                Log.w(P2pSyncApp.TAG, "The last changes of a file could not be saved", e)
            } finally {
                thread.quitSafely()
            }
        }
    }

    companion object {
        const val AUTHORITY = BuildConfig.APPLICATION_ID + ".documents"
        private const val PAGE_SIZE = 200

        private val ROOT_COLUMNS = arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY, Root.COLUMN_ICON, Root.COLUMN_FLAGS, Root.COLUMN_AVAILABLE_BYTES,
            Root.COLUMN_MIME_TYPES)
        private val DOCUMENT_COLUMNS = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS)

        /** The directories shown by other apps, with a hash of their content. */
        private val shown = ConcurrentHashMap<String, Int>()

        fun mimeType(name: String): String =
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
                ?: "application/octet-stream"

        private fun childrenUri(documentId: String): Uri = DocumentsContract.buildChildDocumentsUri(AUTHORITY, documentId)

        /** Tells other apps about changes of the folders, also of those made by other devices. */
        fun notifyChanges(app: P2pSyncApp, phone: PhoneDevice) {
            app.scope.launch(Dispatchers.IO) {
                var roots: Any? = null
                phone.version.collect {
                    if (phone.device.blockedBy() == null) {
                        val current = phone.device.localProfiles()
                            .map { profile -> profile.id() to phone.device.folders.list(profile.id()).map { Triple(it.id(), it.label(), it.readable() to it.writable()) } }
                        if (current != roots)
                            app.contentResolver.notifyChange(DocumentsContract.buildRootsUri(AUTHORITY), null)
                        roots = current
                        shown.forEach { (id, hash) -> if (hash != hash(phone, id)) notify(app, id) }
                    }
                    delay(500)
                }
            }
        }

        private fun notify(context: Context, documentId: String) {
            shown.remove(documentId) // added again when the directory is read
            context.contentResolver.notifyChange(childrenUri(documentId), null)
        }

        /** `null` if the directory is not available anymore. */
        private fun hash(phone: PhoneDevice, documentId: String): Int? {
            val id = DocumentId.parse(documentId)
            var hash = 0
            var last = -1L
            while (true) {
                val page = phone.device.reading {
                    val unit = phone.device.findFolder(id.folder)
                    if (unit?.files?.get(id.entry) == null) null else unit.files.list(id.entry, last, PAGE_SIZE)
                } ?: return null
                if (page.isEmpty())
                    return hash
                hash = 31 * hash + page.hashCode()
                last = page.last().index()
            }
        }
    }
}
