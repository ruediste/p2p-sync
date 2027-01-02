package io.github.ruediste.p2psync.ui

import android.content.Context
import android.os.SystemClock
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.github.ruediste.p2psync.identity.ProfileId
import com.github.ruediste.p2psync.device.DeviceHaltedException
import com.github.ruediste.p2psync.proto.Device.DeviceProfileConfigurationProto
import com.github.ruediste.p2psync.profile.PersonNames.Kind
import com.github.ruediste.p2psync.profile.PersonNames.PersonName
import com.github.ruediste.p2psync.profile.ProfileSyncUnit
import io.github.ruediste.p2psync.P2pSyncApp
import io.github.ruediste.p2psync.PhoneDevice
import io.github.ruediste.p2psync.R
import io.github.ruediste.p2psync.modifying
import io.github.ruediste.p2psync.reading
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val LightColors = lightColorScheme(
    primary = Color(0xFF1B6B4A), onPrimary = Color.White,
    primaryContainer = Color(0xFFCDEBDB), onPrimaryContainer = Color(0xFF062A1A),
    secondary = Color(0xFF4B635A), secondaryContainer = Color(0xFFD5E8DE), onSecondaryContainer = Color(0xFF0C1F17),
    background = Color(0xFFF8FAF8), surface = Color(0xFFF8FAF8), surfaceContainer = Color(0xFFECF1ED),
    surfaceContainerLow = Color.White,
)
private val DarkColors = darkColorScheme(
    primary = Color(0xFF8FD6B2), onPrimary = Color(0xFF00391F),
    primaryContainer = Color(0xFF0F5235), onPrimaryContainer = Color(0xFFCDEBDB),
    secondary = Color(0xFFB4CCC0), secondaryContainer = Color(0xFF344C42), onSecondaryContainer = Color(0xFFD5E8DE),
    background = Color(0xFF101412), surface = Color(0xFF101412), surfaceContainer = Color(0xFF1B211E),
    surfaceContainerLow = Color(0xFF181D1A),
)

@Composable
fun P2pSyncTheme(content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors, content = content)

/** What the screens need from the application. */
class Ui(val app: P2pSyncApp, val phone: PhoneDevice, val snackbars: SnackbarHostState) {
    val device get() = phone.device

    fun text(@StringRes id: Int, vararg arguments: Any): String = app.getString(id, *arguments)

    /** Can be called on any thread. */
    fun message(text: String) {
        app.scope.launch(Dispatchers.Main) {
            snackbars.currentSnackbarData?.dismiss()
            snackbars.showSnackbar(text)
        }
    }

    /**
     * Changes something in the background. It is completed even if the user leaves the screen. If it
     * fails, the user is told why.
     */
    fun run(@StringRes failure: Int, onSuccess: () -> Unit = {}, action: suspend () -> Unit) {
        app.scope.launch(Dispatchers.Main) {
            try {
                withContext(Dispatchers.IO) { action() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: DeviceHaltedException) {
                return@launch // the user has to restart the app
            } catch (e: Exception) {
                message(text(failure) + ": " + (e.message ?: e.toString()))
                return@launch
            } catch (e: OutOfMemoryError) {
                // would end the app otherwise
                android.util.Log.w(P2pSyncApp.TAG, "Not enough memory", e)
                message(text(failure))
                return@launch
            }
            onSuccess()
        }
    }

    fun <T> read(profile: ProfileId, block: (ProfileSyncUnit) -> T): T = device.reading { block(device.profileSyncUnit(profile)) }

    fun <T> modify(profile: ProfileId, block: (ProfileSyncUnit) -> T): T = device.modifying { block(device.profileSyncUnit(profile)) }

    /** The selected profile, or the first one. `null` if there is no profile yet. */
    fun currentProfile(): ProfileId? {
        val profiles = device.localProfiles().map { it.id() }
        val selected = app.settings.currentProfile
        return if (selected in profiles) selected else profiles.firstOrNull()
    }

    /** The names of the profiles in the contact list. */
    fun names(profile: ProfileId): Map<ProfileId, String> =
        read(profile) { it.contacts.list() }.filter { it.profileId() != null }.associate { it.profileId() to it.displayName() } +
                (profile to text(R.string.myself))

    /** For places with little space. */
    fun describe(name: PersonName): String = when (name.kind()!!) {
        Kind.MYSELF -> text(R.string.myself)
        Kind.CONTACT -> name.name()
        Kind.NOT_IN_CONTACTS -> text(R.string.not_in_contacts, name.name())
    }
}

val LocalUi = staticCompositionLocalOf<Ui> { error("Not provided") }

/**
 * Reads from the device in the background, and again whenever it has changed. The previous value
 * remains visible in the meantime.
 *
 * @param poll whether to also read regularly, for values which change without notification
 */
@Composable
fun <T> deviceValue(vararg keys: Any?, initial: T, poll: Boolean = false, block: Ui.() -> T): State<T> {
    val ui = LocalUi.current
    val owner = LocalLifecycleOwner.current
    val result = remember(*keys) { mutableStateOf(initial) }
    val current by rememberUpdatedState(block)
    LaunchedEffect(ui, *keys) {
        val settings = ui.app.settings.version
        val ticks = flow { while (poll) { emit(Unit); delay(1000) } }
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            merge(ui.phone.version, settings, ticks).conflate().collect {
                val start = SystemClock.elapsedRealtime()
                try {
                    result.value = withContext(Dispatchers.IO) { current(ui) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: DeviceHaltedException) {
                    // keep showing what is there
                } catch (e: RuntimeException) {
                    // for example, the profile has just been removed
                    android.util.Log.d(P2pSyncApp.TAG, "Could not refresh a screen", e)
                }
                // while a lot changes, reading must not use most of the time
                delay(maxOf(100, 4 * (SystemClock.elapsedRealtime() - start)))
            }
        }
    }
    return result
}

/** A screen reached from another one. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DetailScreen(title: String, onBack: () -> Unit, actions: @Composable () -> Unit = {},
    content: @Composable (PaddingValues) -> Unit) {
    Scaffold(
        modifier = Modifier.imePadding(),
        topBar = {
            TopAppBar(title = { Text(title, maxLines = 1) }, actions = { actions() },
                navigationIcon = { ActionIcon(R.drawable.ic_back, stringResource(R.string.back), onBack) })
        },
        snackbarHost = { SnackbarHost(LocalUi.current.snackbars) }, content = content)
}

@Composable
fun ActionIcon(@DrawableRes icon: Int, description: String, onClick: () -> Unit, enabled: Boolean = true) =
    IconButton(onClick = onClick, enabled = enabled) { Icon(painterResource(icon), description) }

@Composable
fun ScrollColumn(padding: PaddingValues, content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp), content = content)

@Composable
fun Section(title: String? = null, content: @Composable ColumnScope.() -> Unit) = Card(
    Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(MaterialTheme.colorScheme.surfaceContainerLow),
    elevation = CardDefaults.cardElevation(1.dp)) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (title != null)
            Text(title, style = MaterialTheme.typography.titleMedium)
        content()
    }
}

@Composable
fun Muted(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
fun EmptyState(text: String, modifier: Modifier = Modifier) =
    Box(modifier.fillMaxSize().padding(32.dp), Alignment.Center) { Muted(text) }

/** Asks before doing something which cannot be undone. */
@Composable
fun ConfirmDialog(title: String, text: String, confirm: String, onDismiss: () -> Unit, onConfirm: () -> Unit) =
    ConfirmDialog(title, { Text(text) }, confirm, onDismiss, onConfirm)

@Composable
fun ConfirmDialog(title: String, content: @Composable () -> Unit, confirm: String, onDismiss: () -> Unit,
    onConfirm: () -> Unit) =
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = content,
        confirmButton = {
            TextButton(onClick = { onDismiss(); onConfirm() },
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(confirm) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } })

/** One of several choices, with an explanation below. */
@Composable
fun RadioOption(tag: String, text: String, explanation: String, selected: Boolean, enabled: Boolean = true, onSelect: () -> Unit) =
    Row(Modifier.fillMaxWidth().selectable(selected, enabled, Role.RadioButton, onClick = onSelect).testTag(tag).padding(vertical = 4.dp)) {
        RadioButton(selected, null, Modifier.padding(end = 12.dp), enabled)
        Column {
            Text(text)
            Muted(explanation)
        }
    }

@Composable
fun NameDialog(title: String, initial: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var name by rememberSaveable { mutableStateOf(initial) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) },
        text = {
            OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.name)) }, singleLine = true)
        },
        confirmButton = {
            TextButton(onClick = { onDismiss(); onConfirm(name.trim()) }, enabled = name.isNotBlank()) {
                Text(stringResource(R.string.ok))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } })
}

fun displayName(ui: Ui, config: DeviceProfileConfigurationProto): String =
    config.profileName.ifBlank { ui.text(R.string.unnamed_profile) }

fun shortName(ui: Ui, names: Map<ProfileId, String>, profile: ProfileId): String =
    names[profile] ?: ui.text(R.string.unknown_profile, profile.hex().take(8))

fun size(context: Context, bytes: Long): String = Formatter.formatShortFileSize(context, bytes)

/** How long ago, for a time in a sentence. */
fun ago(context: Context, millis: Long): String = DateUtils.getRelativeTimeSpanString(millis,
    System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS, 0).toString().let {
        // a date is not a relative time
        if (System.currentTimeMillis() - millis < DateUtils.WEEK_IN_MILLIS) it
        else context.getString(R.string.on_date, DateUtils.formatDateTime(context, millis, DateUtils.FORMAT_SHOW_DATE))
    }

/** The time for today, the date otherwise. */
fun shortTime(context: Context, millis: Long): String =
    if (DateUtils.isToday(millis)) DateUtils.formatDateTime(context, millis, DateUtils.FORMAT_SHOW_TIME)
    else DateUtils.formatDateTime(context, millis, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_ALL)

fun dateTime(context: Context, millis: Long): String = DateUtils.formatDateTime(context, millis,
    DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_ABBREV_ALL)
