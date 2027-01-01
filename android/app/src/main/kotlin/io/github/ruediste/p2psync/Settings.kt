package io.github.ruediste.p2psync

import android.content.Context
import androidx.core.content.edit
import com.github.ruediste.p2psync.identity.ProfileId
import com.github.ruediste.p2psync.sync.SyncWindowRules
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.util.HexFormat

/** What only concerns this phone, and is not part of the device. */
class Settings(context: Context) {
    /**
     * A sync window which has been opened, or skipped.
     *
     * @param problem why it was skipped or did not work, `null` if it did
     */
    data class Window(val start: Instant, val end: Instant, val peers: Int, val problem: String?)

    private val preferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val mutableVersion = MutableStateFlow(0)

    /** Changes with every setting. */
    val version: StateFlow<Int> = mutableVersion

    private fun change(action: android.content.SharedPreferences.Editor.() -> Unit) {
        preferences.edit { action() }
        synchronized(mutableVersion) { mutableVersion.value++ }
    }

    /** The profile selected last. It might not exist anymore. */
    var currentProfile: ProfileId?
        get() = preferences.getString("currentProfile", null)?.let { ProfileId.fromBytes(HexFormat.of().parseHex(it)) }
        set(value) = change { putString("currentProfile", value?.hex()) }

    /** Whether the user has decided about synchronizing in the background. */
    val isSyncIntervalDecided: Boolean
        get() = preferences.contains("syncIntervalMinutes")

    /**
     * The time between two sync windows, `null` to not synchronize in the background. This is also
     * the case until the user has agreed.
     */
    var syncInterval: Duration?
        get() {
            val stored = preferences.getLong("syncIntervalMinutes", 0)
            return SyncWindowRules.INTERVALS.firstOrNull { it.toMinutes() == stored }
        }
        set(value) = change { putLong("syncIntervalMinutes", value?.toMinutes() ?: 0) }

    /** Whether a Wi-Fi with limited data, such as the hotspot of another phone, is used. */
    var useMeteredNetworks: Boolean
        get() = preferences.getBoolean("useMeteredNetworks", false)
        set(value) = change { putBoolean("useMeteredNetworks", value) }

    /** The windows of the last two days, the latest one first. */
    fun windows(): List<Window> {
        val array = JSONArray(preferences.getString("windows", "[]"))
        return (0 until array.length()).map { array.getJSONObject(it) }.map {
            Window(
                Instant.ofEpochMilli(it.getLong("start")), Instant.ofEpochMilli(it.getLong("end")),
                it.getInt("peers"), if (it.has("problem")) it.getString("problem") else null
            )
        }
    }

    @Synchronized
    fun addWindow(window: Window) {
        val limit = Instant.now().minus(Duration.ofDays(2))
        val array = JSONArray()
        (listOf(window) + windows().filter { it.end.isAfter(limit) }).take(200).forEach {
            array.put(
                JSONObject().put("start", it.start.toEpochMilli()).put("end", it.end.toEpochMilli())
                    .put("peers", it.peers).put("problem", it.problem)
            )
        }
        change { putString("windows", array.toString()) }
    }

    /** The receive time of the latest message the user has been notified about. */
    fun notifiedUntil(profile: ProfileId): Long = preferences.getLong("notified-" + profile.hex(), 0)

    fun setNotifiedUntil(profile: ProfileId, millis: Long) =
        preferences.edit { putLong("notified-" + profile.hex(), millis) }
}
