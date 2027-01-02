package io.github.ruediste.p2psync.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.sp
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.github.ruediste.p2psync.identity.FullGuid
import com.github.ruediste.p2psync.identity.ProfileId
import com.github.ruediste.p2psync.photo.PhotoHash
import com.github.ruediste.p2psync.sharing.SharedUnitType
import io.github.ruediste.p2psync.P2pSyncApp
import io.github.ruediste.p2psync.P2pSyncApp.DeviceState
import io.github.ruediste.p2psync.PhoneDevice
import io.github.ruediste.p2psync.R
import io.github.ruediste.p2psync.background.SyncScheduler
import java.util.HexFormat

class MainActivity : ComponentActivity() {
    /** Files shared by another app, which have not been attached to a draft yet. */
    private val shared = mutableStateOf<SharedContent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null)
            handle(intent)
        val app = P2pSyncApp.of(this)
        setContent {
            P2pSyncTheme {
                val state by app.deviceState.collectAsStateWithLifecycle()
                when (val current = state) {
                    DeviceState.Opening -> Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
                    is DeviceState.Migrating -> Migration(current.completed, current.total)
                    is DeviceState.Failed ->
                        if (current.newer) Problem(stringResource(R.string.device_newer), stringResource(R.string.device_newer_text), current.message)
                        else Problem(stringResource(R.string.device_failed), stringResource(R.string.device_failed_text), current.message)
                    is DeviceState.Ready -> Main(app, current.device, shared.value) { shared.value = null }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent) {
        intent.getStringExtra(EXTRA_PROFILE)?.let {
            P2pSyncApp.of(this).settings.currentProfile = ProfileId.fromBytes(HexFormat.of().parseHex(it))
        }
        val files = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE ->
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> return
        }
        // another app could otherwise make this one send its own database
        shared.value = SharedContent(intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty(),
            files.filter { it.scheme == "content" }, intent.component?.className == ALBUM_TARGET)
    }

    override fun onStart() {
        super.onStart()
        isVisible = true
        // exact alarms could have been permitted in the settings
        SyncScheduler.schedule(this)
    }

    override fun onStop() {
        isVisible = false
        super.onStop()
    }

    companion object {
        const val EXTRA_PROFILE = "profile"

        /** The name in the manifest of the target for sharing with an album. */
        const val ALBUM_TARGET = "io.github.ruediste.p2psync.ui.AddToAlbum"

        /** Whether the user is looking at the app. */
        @Volatile
        var isVisible = false
            private set

        /** The person whose conversation is open, also while the app is not visible. */
        @Volatile
        var shownConversation: ProfileId? = null
    }
}

/** @param album whether the files should be added to an album instead of a message */
data class SharedContent(val text: String, val files: List<Uri>, val album: Boolean = false)

/** Shown while the data is converted after an update. */
@Composable
private fun Migration(completed: Int, total: Int) {
    Scaffold { padding ->
        ScrollColumn(padding) {
            Section(stringResource(R.string.migrating)) {
                LinearProgressIndicator({ completed.toFloat() / total }, Modifier.fillMaxWidth())
            }
        }
    }
}

/** Shown if the device cannot be used anymore. */
@Composable
private fun Problem(title: String, explanation: String, message: String) {
    val context = LocalContext.current
    Scaffold { padding ->
        ScrollColumn(padding) {
            Section(title) {
                Text(explanation)
                Muted(message)
                Button(onClick = {
                    val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)!!
                    context.startActivity(Intent.makeRestartActivityTask(intent.component))
                    Runtime.getRuntime().exit(0)
                }) { Text(stringResource(R.string.restart)) }
            }
        }
    }
}

private class Tab(val route: String, val label: Int, val icon: Int)

private val TABS = listOf(
    Tab("messages", R.string.messages, R.drawable.ic_mail),
    Tab("contacts", R.string.contacts, R.drawable.ic_contacts),
    Tab("folders", R.string.folders, R.drawable.ic_folder),
    Tab("photos", R.string.photos, R.drawable.ic_photo),
    Tab("devices", R.string.my_devices, R.drawable.ic_devices),
)

private enum class TermsState { NEW, CHANGED, ACCEPTED }

@Composable
private fun Main(app: P2pSyncApp, phone: PhoneDevice, shared: SharedContent?, onSharedHandled: () -> Unit) {
    val ui = remember(phone) { Ui(app, phone, SnackbarHostState()) }
    CompositionLocalProvider(LocalUi provides ui) {
        KeepConnected()
        val halted by deviceValueUnchecked { device.haltedBy() }
        val error = halted
        if (error != null) {
            Problem(stringResource(R.string.device_halted), stringResource(R.string.restart_explanation), error.message ?: error.toString())
            return@CompositionLocalProvider
        }
        // null while reading
        val terms by deviceValue<TermsState?>(initial = null) {
            if (device.terms.isAccepted) TermsState.ACCEPTED
            else if (device.terms.isChanged) TermsState.CHANGED else TermsState.NEW
        }
        if (terms != TermsState.ACCEPTED) {
            terms?.let { TermsScreen(it == TermsState.CHANGED) }
            return@CompositionLocalProvider
        }
        val hasProfile by deviceValue<Boolean?>(initial = null) { currentProfile() != null }
        when (hasProfile) {
            null -> {}
            false -> SetupScreen()
            true -> {
                val decided by deviceValue<Boolean?>(initial = null) { app.settings.isSyncIntervalDecided }
                when (decided) {
                    null -> {}
                    false -> BackgroundQuestion()
                    true -> Navigation(shared, onSharedHandled)
                }
            }
        }
    }
}

@Composable
private fun Navigation(shared: SharedContent?, onSharedHandled: () -> Unit) {
    val navigation = rememberNavController()
    // what another app has shared, until the user has chosen a person
    var pending by remember { mutableStateOf<SharedContent?>(null) }
    LaunchedEffect(shared) {
        if (shared != null) {
            pending = shared
            onSharedHandled()
            navigation.navigate(if (shared.album) "addToAlbum" else "newMessage?shared=true")
        }
    }
    val back: () -> Unit = { navigation.popBackStack() }
    NavHost(navigation, "messages") {
        composable("messages") { TabScreen(navigation) { MessagesScreen(it, navigation) } }
        composable("contacts") { TabScreen(navigation) { ContactsScreen(it, navigation) } }
        composable("folders") { TabScreen(navigation) { SharedFoldersScreen(it, navigation) } }
        composable("photos") { TabScreen(navigation) { PhotosScreen(it, navigation) } }
        composable("devices") { TabScreen(navigation) { DevicesScreen(it, navigation) } }
        composable("addDevice") { AddDeviceScreen(back) }
        composable("useExisting") {
            UseExistingScreen(back) { navigation.popBackStack("messages", inclusive = false) }
        }
        composable("settings") {
            DetailScreen(stringResource(R.string.settings), back) { padding -> SettingsScreen(padding) }
        }
        composable("profiles") {
            DetailScreen(stringResource(R.string.details), back) {
                ProfilesScreen(it, { navigation.navigate("addDevice") }) { navigation.navigate("useExisting") }
            }
        }
        composable("conversation/{person}") {
            ConversationScreen(ProfileId.fromBytes(HexFormat.of().parseHex(it.arguments!!.getString("person"))), navigation)
        }
        composable("newMessage?shared={shared}",
            listOf(navArgument("shared") { type = NavType.BoolType; defaultValue = false })) { entry ->
            NewMessageScreen(navigation) { person ->
                DraftModel.shared = if (entry.arguments!!.getBoolean("shared")) pending else null
                pending = null
                navigation.popBackStack()
                navigation.navigate(conversationRoute(person))
            }
        }
        composable("contact?id={id}", listOf(navArgument("id") { type = NavType.StringType; nullable = true })) {
            ContactScreen(it.arguments?.getString("id")?.let(FullGuid::fromHex), navigation)
        }
        composable("blocked") {
            DetailScreen(stringResource(R.string.blocked_people), back) { BlockedScreen(it) }
        }
        composable("addContact") { AddContactScreen(navigation) }
        composable("files/{folder}") { FilesScreen(FullGuid.fromHex(it.arguments!!.getString("folder")), back) }
        composable("photo/{photo}?album={album}", ALBUM) {
            PhotoScreen(PhotoHash.fromHex(it.arguments!!.getString("photo")), album(it), back)
        }
        composable("addPhotos?album={album}", ALBUM) { AddPhotosScreen(album(it), back) }
        composable("album/{album}") { AlbumScreen(album(it)!!, navigation, back) }
        composable("albumMembers/{album}") {
            val album = album(it)!!
            MembersScreen(album, SharedUnitType.ALBUM, { navigation.navigate("inviteToAlbum/${album.hex()}") }, back)
        }
        composable("inviteToAlbum/{album}") { InviteScreen(album(it)!!, SharedUnitType.ALBUM, navigation) }
        composable("addToAlbum") {
            // remains the same while this screen is visible
            val files = remember { pending?.files.orEmpty() }
            AddSharedToAlbumScreen(files, navigation) { pending = null }
        }
        composable("photoBackup") { PhotoBackupScreen(navigation, back) }
        composable("photoSettings") { PhotoSettingsScreen(navigation, back) }
        composable("freeUpSpace") { FreeUpSpaceScreen(back) }
        composable("recycleBin?album={album}", ALBUM) { RecycleBinScreen(album(it), back) }
        composable("photoFailures") { PhotoFailuresScreen(back) }
        composable("members/{folder}") { 
            val folder = FullGuid.fromHex(it.arguments!!.getString("folder"))
            MembersScreen(folder, SharedUnitType.FOLDER, { navigation.navigate("inviteToFolder/${folder.hex()}") }, back)
        }
        composable("inviteToFolder/{folder}") {
            InviteScreen(FullGuid.fromHex(it.arguments!!.getString("folder")), SharedUnitType.FOLDER, navigation)
        }
    }
}

/** The photo library is shown if there is none. */
private val ALBUM = listOf(navArgument("album") { type = NavType.StringType; nullable = true })

private fun album(entry: NavBackStackEntry): FullGuid? = entry.arguments?.getString("album")?.let(FullGuid::fromHex)

/** Shows one of the main screens. */
fun NavController.openTab(route: String) = navigate(route) {
    popUpTo("messages") { saveState = true }
    launchSingleTop = true
    restoreState = true
}

/** One of the main screens, with the navigation at the bottom. */
@Composable
private fun TabScreen(navigation: NavHostController, content: @Composable (androidx.compose.foundation.layout.PaddingValues) -> Unit) {
    val entry by navigation.currentBackStackEntryAsState()
    val unread by deviceValue(initial = 0) {
        val unit = currentProfile()?.let { device.findProfileSyncUnit(it) }
        if (unit == null) 0 else read(unit.owner) { it.messages.unreadCount() }
    }
    // there is not enough space for the labels with a large font
    val labelSize = (12 / LocalDensity.current.fontScale.coerceAtLeast(1f)).sp
    val route = entry?.destination?.route
    Scaffold(
        topBar = {
            if (route != "devices")
                StatusLine(route) { if (it == "devices") navigation.openTab(it) else navigation.navigate(it) }
        },
        snackbarHost = { SnackbarHost(LocalUi.current.snackbars) },
        bottomBar = {
            NavigationBar {
                for (tab in TABS)
                    NavigationBarItem(
                        selected = route == tab.route,
                        onClick = { navigation.openTab(tab.route) },
                        icon = {
                            BadgedBox(badge = {
                                if (tab.route == "messages" && unread > 0) Badge { Text("$unread") }
                            }) { Icon(painterResource(tab.icon), null) }
                        },
                        label = { Text(stringResource(tab.label), maxLines = 1, softWrap = false, fontSize = labelSize) })
            }
        }, content = content)
}
