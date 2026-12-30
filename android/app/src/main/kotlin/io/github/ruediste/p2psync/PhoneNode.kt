package io.github.ruediste.p2psync

import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings.Global
import com.github.ruediste.p2psync.folder.FolderAccessAppCtrl
import com.github.ruediste.p2psync.node.NetworkAppCtrl
import com.github.ruediste.p2psync.node.NetworkConfig
import com.github.ruediste.p2psync.node.Node
import com.github.ruediste.p2psync.sync.SyncWindowAppCtrl
import io.github.ruediste.p2psync.platform.FolderDocumentsProvider
import io.github.ruediste.p2psync.platform.MessageNotifier
import io.github.ruediste.p2psync.platform.WifiMonitor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.IOException
import java.time.Duration
import java.util.function.Supplier

/**
 * The node of this phone, with everything keeping it running. It remains open as long as the
 * process exists. The storage survives when the process is killed.
 */
class PhoneNode(app: P2pSyncApp) {
    val node = Node()

    /** Runs the network while the app is visible, and during sync windows. */
    val network: NetworkAppCtrl
    val syncWindow: SyncWindowAppCtrl

    /** The files opened by other apps. */
    val folderAccess: FolderAccessAppCtrl
    val wifi: WifiMonitor

    private val mutableVersion = MutableStateFlow(0L)

    /** Changes each time the data of the node or the state of the network changes. */
    val version: StateFlow<Long> = mutableVersion

    init {
        val database = File(app.filesDir, "node.db")
        val name = Global.getString(app.contentResolver, Global.DEVICE_NAME)?.takeIf { it.isNotBlank() }
            ?: Build.MODEL
        if (!database.exists())
            create(database, name)
        try {
            node.start(database.path, name)
        } catch (e: Exception) {
            node.close()
            throw e
        }
        network = NetworkAppCtrl(node, NetworkConfig::localNetwork, Duration.ofSeconds(15))
        syncWindow = SyncWindowAppCtrl(node, network)
        folderAccess = FolderAccessAppCtrl(node)

        // Without it, the phone ignores the packets used to find other nodes
        val multicast = app.getSystemService(WifiManager::class.java).createMulticastLock("p2psync:discovery")
        multicast.setReferenceCounted(false)
        network.changed.addListener {
            if (it.state() == NetworkAppCtrl.State.STOPPED) multicast.release() else multicast.acquire()
            changed()
        }
        wifi = WifiMonitor(app) { network.restart() }
        node.changed.addListener { changed() }
        node.blocked.addListener { changed() }
        MessageNotifier(app, this).start()
        FolderDocumentsProvider.notifyChanges(app, this)
    }

    /**
     * Creates the database using another name first. Otherwise, an incomplete one would remain if the
     * process is killed, which could never be opened.
     */
    private fun create(database: File, name: String) {
        val temporary = File(database.path + ".new")
        temporary.delete()
        Node().use {
            it.start(temporary.path, name)
            // The storage of a phone is limited, so the user selects what is downloaded
            it.folders.isOnlySelected = true
        }
        if (!temporary.renameTo(database))
            throw IOException("The database could not be created")
    }

    private fun changed() {
        synchronized(mutableVersion) { mutableVersion.value++ }
    }
}

/** Reads from the node while holding its lock. */
fun <T> Node.reading(block: () -> T): T = read(Supplier { block() })

/** Changes the node, see [Node.modify]. */
fun <T> Node.modifying(block: () -> T): T = modify(Supplier { block() })
