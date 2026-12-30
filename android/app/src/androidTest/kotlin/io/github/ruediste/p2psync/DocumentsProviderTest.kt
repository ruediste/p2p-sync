package io.github.ruediste.p2psync

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.github.ruediste.p2psync.folder.SharedFolderStore
import com.github.ruediste.p2psync.identity.FullGuid
import com.github.ruediste.p2psync.identity.ProfileId
import io.github.ruediste.p2psync.platform.SharedFolderDocumentsProvider
import io.github.ruediste.p2psync.platform.SharedFolderDocumentsProvider.DocumentId
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Random

/**
 * Accesses the files of a folder like another app would do, by the content resolver. Uses the device of
 * the app, with a profile which is removed afterwards.
 */
@RunWith(AndroidJUnit4::class)
class DocumentsProviderTest {
    private val app = P2pSyncApp.of(InstrumentationRegistry.getInstrumentation().targetContext)
    private val device = app.awaitDeviceBlocking()!!.device
    private lateinit var profile: ProfileId
    private lateinit var folder: FullGuid
    private lateinit var root: Uri
    private val resolver: ContentResolver get() = app.contentResolver

    @Before
    fun setUp() {
        // the permission to access all documents, which the file picker has
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .adoptShellPermissionIdentity("android.permission.MANAGE_DOCUMENTS")
        profile = device.createProfile("Provider test")
        folder = device.folders.create(profile, "Documents")
        root = uri(SharedFolderStore.ROOT)
    }

    @After
    fun tearDown() {
        device.removeProfile(profile)
        InstrumentationRegistry.getInstrumentation().uiAutomation.dropShellPermissionIdentity()
    }

    private fun uri(entry: FullGuid): Uri = DocumentsContract.buildDocumentUriUsingTree(
        DocumentsContract.buildTreeDocumentUri(SharedFolderDocumentsProvider.AUTHORITY,
            DocumentId(profile, folder, SharedFolderStore.ROOT).toString()), DocumentId(profile, folder, entry).toString())

    private fun children(parent: Uri): Map<String, Long> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(parent, DocumentsContract.getDocumentId(parent))
        val result = sortedMapOf<String, Long>()
        resolver.query(children, arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_SIZE), null, null, null)!!.use {
            while (it.moveToNext())
                result[it.getString(0)] = it.getLong(1)
        }
        return result
    }

    private fun stored(document: Uri): ByteArray {
        val out = ByteArrayOutputStream()
        device.folders.writeFile(folder, DocumentId.parse(DocumentsContract.getDocumentId(document)).entry, out)
        return out.toByteArray()
    }

    /** Verifies that the folder is offered with the label chosen by the user. */
    @Test
    fun folderIsRoot() {
        val titles = ArrayList<String>()
        resolver.query(DocumentsContract.buildRootsUri(SharedFolderDocumentsProvider.AUTHORITY),
            arrayOf(Root.COLUMN_TITLE, Root.COLUMN_SUMMARY), null, null, null)!!.use {
            while (it.moveToNext())
                titles.add(it.getString(0) + "/" + it.getString(1))
        }
        assertTrue("$titles", "Documents/Folder of Provider test" in titles)
    }

    /**
     * Creates, writes, renames, moves and deletes files. Verifies the content of the directories
     * after each step, and that the id remains the same.
     */
    @Test
    fun filesAreManaged() {
        val directory = DocumentsContract.createDocument(resolver, root, Document.MIME_TYPE_DIR, "inner")!!
        val file = DocumentsContract.createDocument(resolver, root, "text/plain", "a.txt")!!
        val second = DocumentsContract.createDocument(resolver, root, "text/plain", "a.txt")!!
        resolver.openOutputStream(file, "wt")!!.use { it.write("hello".toByteArray()) }
        assertEquals(mapOf("a (1).txt" to 0L, "a.txt" to 5L, "inner" to 0L), children(root))
        assertEquals("hello", resolver.openInputStream(file)!!.use { String(it.readBytes()) })
        assertEquals("text/plain", resolver.getType(file))

        DocumentsContract.renameDocument(resolver, file, "b.txt")
        DocumentsContract.moveDocument(resolver, file, root, directory)
        assertEquals(mapOf("b.txt" to 5L), children(directory))
        assertEquals("hello", String(stored(file)))

        assertTrue(DocumentsContract.deleteDocument(resolver, second))
        assertEquals(setOf("inner"), children(root).keys)
    }

    /**
     * Writes a large file and changes the middle of it using random access. Verifies the content by
     * reading the folder itself, and the changed file by another random access.
     */
    @Test
    fun largeFileIsChangedInPlace() {
        val data = ByteArray(20_000_000).also { Random(1).nextBytes(it) }
        val file = DocumentsContract.createDocument(resolver, root, "application/octet-stream", "large.bin")!!
        resolver.openOutputStream(file, "w")!!.use { it.write(data) }
        waitForContent(file, data)

        val patch = ByteArray(100_000) { 7 }
        resolver.openFileDescriptor(file, "rw")!!.use {
            Os.lseek(it.fileDescriptor, 10_000_000, OsConstants.SEEK_SET)
            var written = 0
            while (written < patch.size)
                written += Os.write(it.fileDescriptor, patch, written, patch.size - written)
            Os.fsync(it.fileDescriptor)
            assertEquals(data.size.toLong(), Os.fstat(it.fileDescriptor).st_size)
        }
        patch.copyInto(data, 10_000_000)
        waitForContent(file, data)
    }

    /** The file is released asynchronously after it was closed. */
    private fun waitForContent(file: Uri, expected: ByteArray) {
        val end = System.currentTimeMillis() + 10_000
        while (!stored(file).contentEquals(expected) && System.currentTimeMillis() < end)
            Thread.sleep(50)
        assertArrayEquals(expected, stored(file))
    }

    /** Verifies that a profile without access cannot open a file. */
    @Test
    fun otherProfileIsRefused() {
        val file = device.folders.addFile(profile, folder, SharedFolderStore.ROOT, "secret.txt", false, 0,
            ByteArrayInputStream(byteArrayOf(1)))
        val other = device.createProfile("Other")
        try {
            val document = DocumentsContract.buildDocumentUri(SharedFolderDocumentsProvider.AUTHORITY,
                DocumentId(other, folder, file).toString())
            assertThrows(Exception::class.java) { resolver.openInputStream(document)!!.close() }
        } finally {
            device.removeProfile(other)
        }
        assertFalse(children(root).isEmpty())
    }
}
