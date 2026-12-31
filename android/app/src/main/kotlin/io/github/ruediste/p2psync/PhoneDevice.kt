package io.github.ruediste.p2psync

import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings.Global
import com.github.ruediste.p2psync.folder.SharedFolderAccessAppCtrl
import com.github.ruediste.p2psync.device.NetworkAppCtrl
import com.github.ruediste.p2psync.device.NetworkConfig
import com.github.ruediste.p2psync.device.Device
import com.github.ruediste.p2psync.photo.PhotoKeep
import com.github.ruediste.p2psync.sync.SyncWindowAppCtrl
import io.github.ruediste.p2psync.platform.AndroidPhotoSource
import io.github.ruediste.p2psync.platform.SharedFolderDocumentsProvider
import io.github.ruediste.p2psync.platform.MessageNotifier
import io.github.ruediste.p2psync.platform.WifiMonitor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.IOException
import java.time.Duration
import java.util.function.Supplier

/**
 * The device of this phone, with everything keeping it running. It remains open as long as the
 * process exists. The storage survives when the process is killed.
 */
class PhoneDevice(app: P2pSyncApp) {
    val device = Device()

    /** Runs the network while the app is visible, and during sync windows. */
    val network: NetworkAppCtrl
    val syncWindow: SyncWindowAppCtrl

    /** The files opened by other apps. */
    val folderAccess: SharedFolderAccessAppCtrl
    val wifi: WifiMonitor

    private val mutableVersion = MutableStateFlow(0L)

    /** Changes each time the data of the device or the state of the network changes. */
    val version: StateFlow<Long> = mutableVersion

    init {
        val database = File(app.filesDir, "device.db")
        val name = Global.getString(app.contentResolver, Global.DEVICE_NAME)?.takeIf { it.isNotBlank() }
            ?: Build.MODEL
        if (!database.exists())
            create(database, name)
        device.photoContents.setSource(AndroidPhotoSource(app))
        // the storage of a phone is limited
        device.photos.setDefaultKeep(PhotoKeep.IMPORTED)
        try {
            device.start(database.path, name)
        } catch (e: Exception) {
            device.close()
            throw e
        }
        network = NetworkAppCtrl(device, NetworkConfig::localNetwork, Duration.ofSeconds(15))
        syncWindow = SyncWindowAppCtrl(device, network)
        folderAccess = SharedFolderAccessAppCtrl(device)

        // Without it, the phone ignores the packets used to find other devices
        val multicast = app.getSystemService(WifiManager::class.java).createMulticastLock("p2psync:discovery")
        multicast.setReferenceCounted(false)
        network.changed.addListener {
            if (it.state() == NetworkAppCtrl.State.STOPPED) multicast.release() else multicast.acquire()
            changed()
        }
        wifi = WifiMonitor(app) { network.restart() }
        device.changed.addListener { changed() }
        device.blocked.addListener { changed() }
        MessageNotifier(app, this).start()
        SharedFolderDocumentsProvider.notifyChanges(app, this)
    }

    /**
     * Creates the database using another name first. Otherwise, an incomplete one would remain if the
     * process is killed, which could never be opened.
     */
    private fun create(database: File, name: String) {
        val temporary = File(database.path + ".new")
        temporary.delete()
        Device().use {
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

/** Reads from the device while holding its lock. */
fun <T> Device.reading(block: () -> T): T = read(Supplier { block() })

/** Changes the device, see [Device.modify]. */
fun <T> Device.modifying(block: () -> T): T = modify(Supplier { block() })
