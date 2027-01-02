package io.github.ruediste.p2psync

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.core.content.edit
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.github.ruediste.p2psync.adddevice.AddDeviceAppCtrl
import com.github.ruediste.p2psync.contact.ContactCode
import com.github.ruediste.p2psync.folder.SharedFolderStore
import com.github.ruediste.p2psync.identity.FullGuid
import com.github.ruediste.p2psync.identity.ParticipantId
import com.github.ruediste.p2psync.identity.ProfileId
import com.github.ruediste.p2psync.libp2p.crypto.KeyType
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey
import com.github.ruediste.p2psync.message.Message.FileAttachment
import com.github.ruediste.p2psync.photo.PhotoService.PhotoFile
import com.github.ruediste.p2psync.status.Suggestion
import com.github.ruediste.p2psync.sync.SyncWindowRules
import io.github.ruediste.p2psync.background.SyncScheduler
import io.github.ruediste.p2psync.platform.Notifications
import io.github.ruediste.p2psync.platform.SharedFolderDocumentsProvider
import io.github.ruediste.p2psync.platform.SharedFolderDocumentsProvider.DocumentId
import io.github.ruediste.p2psync.ui.MainActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime

/** Uses the app like a user would do. The profile is removed afterwards. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class AppTest {
    @get:Rule
    val compose = createEmptyComposeRule()
    private val app = P2pSyncApp.of(InstrumentationRegistry.getInstrumentation().targetContext)
    private val device = app.awaitDeviceBlocking()!!.device
    private lateinit var profile: ProfileId
    private var previousProfile: ProfileId? = null
    private val wasDecided = app.settings.isSyncIntervalDecided
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before
    fun setUp() {
        PlatformTest.permitLocalNetwork()
        device.terms.accept()
        previousProfile = app.settings.currentProfile
        profile = device.createProfile("App test")
        app.settings.currentProfile = profile
        if (!wasDecided)
            app.settings.syncInterval = null // otherwise, the user is asked first
    }

    @After
    fun tearDown() {
        scenario?.close()
        device.removeProfile(profile)
        app.settings.currentProfile = previousProfile
        if (!wasDecided)
            forgetSyncInterval()
    }

    private fun forgetSyncInterval() =
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit(commit = true) { remove("syncIntervalMinutes") }

    private fun launch(intent: Intent = Intent(app, MainActivity::class.java)) {
        scenario = ActivityScenario.launch(intent)
    }

    /** Independent of the position, which changes while the keyboard is appearing. */
    private fun SemanticsNodeInteraction.press() = performSemanticsAction(SemanticsActions.OnClick)

    private fun waitForText(text: String) = compose.waitUntilAtLeastOneExists(hasText(text), 10_000)

    /** The only conversation. */
    private fun conversation() = device.reading { device.profileSyncUnit(profile).messages.conversations(null, 10) }.single()

    /**
     * Adds a contact, and writes a message to oneself. Verifies that it is shown, and that no draft
     * remains.
     */
    @Test
    fun messageIsWrittenAndRead() {
        launch()
        compose.waitUntilAtLeastOneExists(hasText("Contacts"), 10_000)
        compose.onNodeWithText("Contacts").press()
        compose.waitUntilAtLeastOneExists(hasContentDescription("Add contact"), 10_000)
        compose.onNodeWithContentDescription("Add contact").press()
        waitForText("Enter the details by hand")
        compose.onNodeWithText("Enter the details by hand").press()
        compose.waitUntilAtLeastOneExists(hasTestTag("contact0"), 10_000)
        compose.onNodeWithTag("contact0").performTextInput("Zoe")
        compose.onNodeWithText("Save").press()
        waitForText("Messages") // not shown in the form, which contains the name already
        waitForText("Zoe")

        compose.onNodeWithText("Messages").press()
        compose.waitUntilAtLeastOneExists(hasContentDescription("New message"), 10_000)
        compose.onNodeWithContentDescription("New message").press()
        waitForText("Myself (notes)")
        compose.onNodeWithText("Myself (notes)").press()
        compose.waitUntilAtLeastOneExists(hasTestTag("text"), 10_000)
        compose.waitUntil(10_000) {
            runCatching { compose.onNodeWithTag("text").performTextInput("Remember the milk") }.isSuccess
        }
        compose.onNodeWithContentDescription("Send").press()
        compose.waitUntilAtLeastOneExists(hasTestTag("messageStatus"), 10_000)
        compose.onNodeWithContentDescription("Back").press()
        compose.waitUntilAtLeastOneExists(hasTestTag("conversation"), 10_000)
        waitForText("Remember the milk")
        val conversation = conversation()
        assertEquals("Remember the milk", conversation.latest().message().textPreview())
        assertNull(conversation.draft())
    }

    private fun addContact(name: String): ProfileId {
        val id = ProfileId.fromPublicKey(PrivKey.generate(KeyType.ED25519).publicKey())
        device.modifying { device.profileSyncUnit(profile).contacts.add(ContactCode(id, name)) }
        return id
    }

    private fun search(text: String) = compose.onNodeWithTag("searchPeople").performTextReplacement(text)

    private fun waitForNoText(text: String) = compose.waitUntilDoesNotExist(hasText(text), 10_000)

    private fun waitForSuggestions(vararg expected: Suggestion) = compose.waitUntil(10_000) {
        Suggestion.entries.filter {
            compose.onAllNodesWithTag("suggestion-$it").fetchSemanticsNodes().isNotEmpty()
        } == expected.toList()
    }

    private fun addDevice() = device.modifying {
        device.profileSyncUnit(profile).addParticipant(ParticipantId.generate(), "Computer at home", profile, 1)
    }

    /**
     * Starts with a new profile, and adds a contact and a second device. Verifies that only the
     * steps which are still missing are suggested, and that these can be hidden.
     */
    @Test
    fun nextStepsAreSuggested() {
        launch()
        waitForSuggestions(Suggestion.ADD_DEVICE, Suggestion.ADD_CONTACT, Suggestion.ADD_FOLDER, Suggestion.BACK_UP_PHOTOS)
        addContact("Anna")
        waitForSuggestions(Suggestion.ADD_DEVICE, Suggestion.WRITE_MESSAGE, Suggestion.ADD_FOLDER, Suggestion.BACK_UP_PHOTOS)
        addDevice()
        waitForSuggestions(Suggestion.WRITE_MESSAGE, Suggestion.ADD_FOLDER, Suggestion.BACK_UP_PHOTOS)
        compose.onNodeWithText("Hide suggestions").press()
        waitForSuggestions()
    }

    /** Adds a second device without a contact. Verifies that adding a contact is suggested first. */
    @Test
    fun contactIsSuggestedWithSecondDevice() {
        addDevice()
        launch()
        waitForSuggestions(Suggestion.ADD_CONTACT, Suggestion.ADD_FOLDER, Suggestion.BACK_UP_PHOTOS)
    }

    /**
     * Searches for the recipient of a new message. Verifies that only matching people are shown, that
     * somebody who is added in the meantime appears, that adding a contact is offered if nobody is
     * found, and that the conversation is opened.
     */
    @Test
    fun recipientIsSearched() {
        addContact("Anna")
        addContact("Zoë Meier")
        launch()
        compose.waitUntilAtLeastOneExists(hasContentDescription("New message"), 10_000)
        compose.onNodeWithContentDescription("New message").press()
        waitForText("Anna")
        search("MEI zoe")
        waitForNoText("Anna")
        waitForText("Zoë Meier")
        addContact("Zoe Meister")
        waitForText("Zoe Meister")
        search("nobody")
        waitForText("Nobody found")
        waitForText("Add contact")
        search("meier")
        waitForText("Zoë Meier")
        compose.onNodeWithText("Zoë Meier").press()
        compose.waitUntilAtLeastOneExists(hasTestTag("text"), 10_000)
    }

    /**
     * Invites somebody to a folder. Verifies that the person is found by the search, and becomes a
     * member.
     */
    @Test
    fun contactIsInvited() {
        addContact("Anna")
        val zoe = addContact("Zoë")
        val folder = device.folders.create(profile, "Trip")
        launch()
        waitForText("Folders")
        compose.onNodeWithText("Folders").press()
        waitForText("Members")
        compose.onNodeWithText("Members").press()
        waitForText("Invite")
        compose.onNodeWithText("Invite").press()
        waitForText("Anna")
        search("zoe")
        waitForNoText("Anna")
        compose.onNodeWithText("Zoë").press()
        waitForText("Invite Zoë")
        compose.onNodeWithText("Invite").press()
        compose.waitUntil(10_000) { device.folders.members(profile, folder).any { it.profile() == zoe } }
        waitForText("Members")
    }

    /**
     * Opens nested directories of a folder. Verifies that the arrow at the top goes up one level, to
     * the previous scroll position, that the parts of the path can be selected, that the nearest
     * parent is shown after deleting the directory, and that the arrow leaves the folder at its top.
     */
    @Test
    fun positionInFolderIsKept() {
        val folder = device.folders.create(profile, "Documents")
        fun create(parent: FullGuid, name: String) =
            device.modifying { device.findFolder(folder).files.createDirectory(profile, parent, name) }
        val directories = (10..69).map { create(SharedFolderStore.ROOT, "entry $it") }
        val inner = create(directories.last(), "inner")
        val deeper = create(inner, "deeper")
        create(deeper, "deepest")
        launch()
        waitForText("Folders")
        compose.onNodeWithText("Folders").press()
        waitForText("Files")
        compose.onNodeWithText("Files").press()
        waitForText("entry 10")
        compose.onNodeWithTag("files").performScrollToNode(hasText("entry 69"))
        compose.onNodeWithText("entry 69").press()
        waitForText("inner")
        compose.onNodeWithText("inner").press()
        waitForText("deeper")

        compose.onNodeWithContentDescription("Back").press()
        waitForText("inner")
        compose.onAllNodesWithText("deeper").assertCountEquals(0)
        compose.onNodeWithContentDescription("Back").press()
        // also shown in the path of the directory before
        waitForText("entry 68")
        compose.onNodeWithText("entry 69").assertExists()
        compose.onAllNodesWithText("entry 10").assertCountEquals(0)

        compose.onNodeWithText("entry 69").press()
        waitForText("inner")
        compose.onNodeWithText("inner").press()
        waitForText("deeper")
        compose.onNodeWithText("deeper").press()
        waitForText("deepest")
        // the first parts are in a menu
        compose.onNodeWithContentDescription("Show the folders above").press()
        val top = hasText("Documents") and hasClickAction() // not the title
        compose.waitUntilAtLeastOneExists(top, 10_000)
        compose.onNode(top).press()
        waitForText("entry 68")

        compose.onNodeWithText("entry 69").press()
        waitForText("inner")
        compose.onNodeWithText("inner").press()
        waitForText("deeper")
        compose.onNodeWithText("deeper").press()
        waitForText("deepest")
        device.modifying { device.findFolder(folder).files.delete(profile, inner) }
        waitForText("The folder “deeper” was deleted. “entry 69” is shown instead.")
        waitForText("No files")
        compose.onNodeWithContentDescription("Back").press()
        waitForText("entry 68")
        compose.onNodeWithContentDescription("Back").press()
        waitForText("Create folder")
    }

    /**
     * Another app shares a text and a file. Verifies that they are stored as a draft for the chosen
     * person, which remains after the app was closed.
     */
    @Test
    fun sharedFileBecomesDraft() {
        val folder = device.folders.create(profile, "Source")
        val file = device.folders.addFile(profile, folder, SharedFolderStore.ROOT, "photo.jpg", false, 0,
            ByteArrayInputStream(ByteArray(300_000) { 5 }))
        val uri: Uri = android.provider.DocumentsContract.buildDocumentUri(SharedFolderDocumentsProvider.AUTHORITY,
            DocumentId(profile, folder, file).toString())
        launch(Intent(app, MainActivity::class.java).setAction(Intent.ACTION_SEND).setType("image/jpeg")
            .putExtra(Intent.EXTRA_STREAM, uri).putExtra(Intent.EXTRA_TEXT, "Look at this"))
        waitForText("Myself (notes)")
        compose.onNodeWithText("Myself (notes)").press()
        compose.waitUntilAtLeastOneExists(hasText("photo.jpg", substring = true), 15_000)
        scenario!!.close()
        scenario = null
        compose.waitUntil(10_000) { conversation().draft().textPreview() == "Look at this" }
        val draft = conversation().draft()
        val attachment = draft.attachments().single().content() as FileAttachment
        assertEquals("photo.jpg", attachment.name())
        assertEquals("image/jpeg", attachment.mediaType())
        assertEquals(300_000, attachment.size())
    }

    /**
     * Another app shares a photo with "Add to album". Verifies that it is added to the chosen album,
     * and not to the library.
     */
    @Test
    fun sharedPhotoIsAddedToAlbum() {
        compose.waitUntil(10_000) { device.photos.isAvailable(profile) }
        val album = device.albums.create(profile, "Trip")
        val image = java.io.ByteArrayOutputStream()
        android.graphics.Bitmap.createBitmap(400, 300, android.graphics.Bitmap.Config.ARGB_8888)
            .compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, image)
        val folder = device.folders.create(profile, "Source")
        val file = device.folders.addFile(profile, folder, SharedFolderStore.ROOT, "photo.jpg", false, 0,
            ByteArrayInputStream(image.toByteArray()))
        val uri: Uri = android.provider.DocumentsContract.buildDocumentUri(SharedFolderDocumentsProvider.AUTHORITY,
            DocumentId(profile, folder, file).toString())
        launch(Intent().setClassName(app, MainActivity.ALBUM_TARGET).setAction(Intent.ACTION_SEND)
            .setType("image/jpeg").putExtra(Intent.EXTRA_STREAM, uri))
        compose.waitUntilAtLeastOneExists(hasTestTag("targetAlbum"), 10_000)
        compose.onNodeWithTag("targetAlbum").press()
        val photos = com.github.ruediste.p2psync.photo.PhotoCollection.album(profile, album)
        compose.waitUntil(15_000) { device.photos.timeline(photos).size == 1 }
        assertEquals("photo.jpg", device.photos.get(photos, device.photos.timeline(photos).single().original()).name())
        assertEquals(0, device.photos.timeline(profile).size)
    }

    /** @param months the age of the photo */
    private class TestPhoto(private val number: Int, private val months: Long) : PhotoFile {
        private val content = java.io.ByteArrayOutputStream().also {
            val bitmap = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.rgb(number * 4, 100, 200))
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()

        override fun name() = "$number.png"

        override fun size() = content.size.toLong()

        override fun modifiedAt() = ZonedDateTime.of(2026, 6, 15, 12, 0, 0, 0, ZoneOffset.UTC).minusMonths(months)
            .toInstant().toEpochMilli() + number

        override fun open() = ByteArrayInputStream(content)
    }

    /**
     * Shows photos of two months, goes to the earlier one, and opens the albums and returns. Verifies that the
     * header of this month is at the top of the list, also after scrolling a bit and after returning, and that
     * the albums tell whether they are shared.
     */
    @Test
    fun photosAreGroupedByMonth() {
        compose.waitUntil(10_000) { device.photos.isAvailable(profile) }
        device.photos.add(profile, (0 until 60).map { TestPhoto(it, if (it < 30) 0 else 1) })
        device.albums.create(profile, "Trip")
        launch()
        compose.waitUntilAtLeastOneExists(hasText("Photos"), 10_000)
        compose.onNodeWithText("Photos").press()
        compose.waitUntilAtLeastOneExists(hasTestTag("month"), 10_000)
        fun top() = compose.onAllNodes(hasTestTag("month")).fetchSemanticsNodes()
            .minBy { it.positionInRoot.y }.config[SemanticsProperties.Text].single().text
        assertTrue(top().startsWith("June 2026"))
        compose.onAllNodes(hasTestTag("month")).onFirst().press()
        compose.waitUntilAtLeastOneExists(hasText("May 2026"), 10_000)
        compose.onAllNodes(hasTestTag("goToMonth"))[1].press()
        compose.waitUntil(10_000) { top().startsWith("May 2026") }
        compose.onAllNodes(hasTestTag("photo")).onFirst().performTouchInput { swipeUp(durationMillis = 500) }
        assertTrue(top().startsWith("May 2026"))

        compose.onNodeWithTag("albums").press()
        waitForText("0 photos, not shared")
        compose.onNodeWithTag("myPhotos").press()
        compose.waitUntilAtLeastOneExists(hasTestTag("month"), 10_000)
        assertTrue(top().startsWith("May 2026"))
    }

    /**
     * Opens the form for adding a device from "My devices". Verifies that it is told that the data is
     * only on this phone, that the search is running while the form is open, and that it ends
     * afterwards.
     */
    @Test
    fun deviceIsSearchedWhileAdding() {
        launch()
        waitForText("My devices")
        compose.onNodeWithText("My devices").press()
        waitForText("Your data is only on this phone. It is lost if the phone breaks. Add another device to prevent this.")
        compose.onNodeWithText("Add a device").press()
        compose.waitUntil(10_000) { device.addDevice.state() is AddDeviceAppCtrl.Searching }
        compose.waitUntilAtLeastOneExists(hasContentDescription("Back"), 10_000)
        compose.onNodeWithContentDescription("Back").press()
        compose.waitUntil(10_000) { device.addDevice.state() is AddDeviceAppCtrl.Idle }
    }

    /**
     * Opens the app without having accepted the terms. Verifies that they are shown instead of
     * the messages, and that the app can be used after accepting them.
     */
    @Test
    fun termsAreAcceptedFirst() {
        device.modifying { device.setAcceptedTerms(0) }
        launch()
        waitForText("Terms of use")
        compose.onNodeWithText("Messages").assertDoesNotExist()
        compose.onNodeWithText("Accept").press()
        waitForText("Messages")
        assertTrue(device.terms.isAccepted)
    }

    /**
     * Starts the app without having decided about the background. Verifies that nothing is
     * scheduled until the user agrees, and that the question does not appear again.
     */
    @Test
    fun backgroundRequiresConsent() {
        val previous = app.settings.syncInterval
        try {
            forgetSyncInterval()
            SyncScheduler.schedule(app)
            launch()
            waitForText("Synchronize in the background?")
            assertNull(SyncScheduler.nextWindow(app))
            assertTrue(app.getSystemService(android.app.job.JobScheduler::class.java).allPendingJobs.isEmpty())
            compose.onNodeWithText("Synchronize in the background").press()
            waitForText("Contacts")
            assertEquals(Duration.ofMinutes(30), app.settings.syncInterval)
            assertTrue(app.getSystemService(android.app.job.JobScheduler::class.java).allPendingJobs.isNotEmpty())
        } finally {
            app.settings.syncInterval = previous
            SyncScheduler.schedule(app)
        }
    }

    /**
     * Verifies that the notification of a window names the connected devices, and offers to end it.
     */
    @Test
    fun windowNotificationNamesDevices() {
        val notification = Notifications.sync(app, listOf("Bob", "Laptop"))
        assertEquals("Connected to Bob, Laptop", notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(listOf("Stop"), notification.actions.map { it.title.toString() })
    }

    /** Verifies that the next window is on the common grid, and that it can be switched off. */
    @Test
    fun windowsAreScheduled() {
        val previous = app.settings.syncInterval
        try {
            app.settings.syncInterval = Duration.ofHours(1)
            SyncScheduler.schedule(app)
            assertEquals(SyncWindowRules.next(Instant.now(), Duration.ofHours(1)), SyncScheduler.nextWindow(app))
            app.settings.syncInterval = null
            SyncScheduler.schedule(app)
            assertNull(SyncScheduler.nextWindow(app))
            assertTrue(app.getSystemService(android.app.job.JobScheduler::class.java).allPendingJobs.isEmpty())
        } finally {
            app.settings.syncInterval = previous
            SyncScheduler.schedule(app)
        }
    }
}
