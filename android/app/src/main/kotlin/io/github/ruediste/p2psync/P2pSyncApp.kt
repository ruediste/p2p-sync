package io.github.ruediste.p2psync

import android.app.Application
import android.content.Context
import android.util.Log
import com.github.ruediste.p2psync.storage.NewerVersionException
import io.github.ruediste.p2psync.background.SyncScheduler
import io.github.ruediste.p2psync.platform.Notifications
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** Opens the device of this phone, which is shared by everything running in the process. */
class P2pSyncApp : Application() {
    sealed interface DeviceState {
        data object Opening : DeviceState

        /** The data is being converted after an update of the app. */
        data class Migrating(val completed: Int, val total: Int) : DeviceState

        /** @param newer whether the data has been saved by a newer version of the app */
        data class Failed(val message: String, val newer: Boolean) : DeviceState
        data class Ready(val device: PhoneDevice) : DeviceState
    }

    private val mutableState = MutableStateFlow<DeviceState>(DeviceState.Opening)
    val deviceState: StateFlow<DeviceState> = mutableState
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    lateinit var settings: Settings
        private set

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        Notifications.createChannels(this)
        // opening the database can take a moment
        scope.launch(Dispatchers.IO) {
            mutableState.value = try {
                DeviceState.Ready(PhoneDevice(this@P2pSyncApp) {
                    mutableState.value = DeviceState.Migrating(it.completed(), it.total())
                })
            } catch (e: Exception) {
                Log.e(TAG, "Could not open the device", e)
                DeviceState.Failed(e.message ?: e.toString(), e is NewerVersionException)
            }
            SyncScheduler.schedule(this@P2pSyncApp)
        }
    }

    /** Waits for the device, `null` if it cannot be opened. */
    suspend fun awaitDevice(): PhoneDevice? =
        (deviceState.first { it is DeviceState.Ready || it is DeviceState.Failed } as? DeviceState.Ready)?.device

    /** For callers which have to block, such as a content provider. Not for the main thread. */
    fun awaitDeviceBlocking(): PhoneDevice? = runBlocking { withTimeoutOrNull(20_000) { awaitDevice() } }

    companion object {
        const val TAG = "P2pSync"

        fun of(context: Context) = context.applicationContext as P2pSyncApp
    }
}
