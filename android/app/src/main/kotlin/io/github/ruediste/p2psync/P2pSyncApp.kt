package io.github.ruediste.p2psync

import android.app.Application
import android.content.Context
import android.util.Log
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

/** Opens the node of this phone, which is shared by everything running in the process. */
class P2pSyncApp : Application() {
    sealed interface NodeState {
        data object Opening : NodeState
        data class Failed(val message: String) : NodeState
        data class Ready(val node: PhoneNode) : NodeState
    }

    private val mutableState = MutableStateFlow<NodeState>(NodeState.Opening)
    val nodeState: StateFlow<NodeState> = mutableState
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
                NodeState.Ready(PhoneNode(this@P2pSyncApp))
            } catch (e: Exception) {
                Log.e(TAG, "Could not open the node", e)
                NodeState.Failed(e.message ?: e.toString())
            }
            SyncScheduler.schedule(this@P2pSyncApp)
        }
    }

    /** Waits for the node, `null` if it cannot be opened. */
    suspend fun awaitNode(): PhoneNode? =
        (nodeState.first { it != NodeState.Opening } as? NodeState.Ready)?.node

    /** For callers which have to block, such as a content provider. Not for the main thread. */
    fun awaitNodeBlocking(): PhoneNode? = runBlocking { withTimeoutOrNull(20_000) { awaitNode() } }

    companion object {
        const val TAG = "P2pSync"

        fun of(context: Context) = context.applicationContext as P2pSyncApp
    }
}
