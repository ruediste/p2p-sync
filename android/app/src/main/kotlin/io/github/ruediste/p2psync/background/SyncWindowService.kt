package io.github.ruediste.p2psync.background

import android.app.NotificationManager
import android.app.Service
import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.github.ruediste.p2psync.sync.SyncWindowRules
import io.github.ruediste.p2psync.P2pSyncApp
import io.github.ruediste.p2psync.platform.Notifications
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Keeps the process and the phone running during a sync window. The notification tells which devices
 * are connected, and lets the user end the window.
 */
class SyncWindowService : Service() {
    private var job: Job? = null

    /** The user has ended the window, possibly before it was opened. */
    @Volatile
    private var ended = false

    /** The connected devices named by the notification. */
    @Volatile
    private var shown = emptyList<String>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = P2pSyncApp.of(this)
        if (intent?.action == ACTION_END) {
            ended = true
            cancelWindow(app)
            // the window could have ended just before
            if (job?.isActive != true)
                stopSelf()
            return START_NOT_STICKY
        }
        val active = job?.isActive == true
        if (!active)
            shown = emptyList()
        startForeground(Notifications.SYNC_ID, Notifications.sync(this, shown),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        if (active)
            return START_NOT_STICKY // the alarm of the next window, while a long one is open
        ended = false
        val lock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "p2psync:window")
        // released at the end of the window, the timeout is only a precaution
        lock.acquire(SyncWindowRules.MAX_DURATION_CHARGING.plusMinutes(5).toMillis())
        job = app.scope.launch(Dispatchers.IO) {
            val notification = launch { showConnected(app) }
            try {
                SyncScheduler.runWindow(app, canBeLong = true) { ended }
            } finally {
                // it would reappear if it was updated after the service has stopped
                notification.cancelAndJoin()
                if (lock.isHeld)
                    lock.release()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    /** Keeps the notification up to date. */
    private suspend fun showConnected(app: P2pSyncApp) {
        val manager = getSystemService(NotificationManager::class.java)
        val phone = app.awaitDevice() ?: return
        while (true) {
            delay(1000)
            val connected = try {
                phone.device.status.connected()
            } catch (e: RuntimeException) {
                Log.d(P2pSyncApp.TAG, "Could not update the notification", e)
                continue // for example, the network has just been stopped
            }
            if (connected != shown && !ended) {
                shown = connected
                manager.notify(Notifications.SYNC_ID, Notifications.sync(this, connected))
            }
        }
    }

    /** Android does not limit the time of this type at the moment. If it did, it would stop the app otherwise. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        ended = true
        cancelWindow(P2pSyncApp.of(this))
        stopSelf()
    }

    /** Without the service, the phone must not be kept awake. */
    override fun onDestroy() {
        if (job?.isActive == true) {
            ended = true
            cancelWindow(P2pSyncApp.of(this))
        }
    }

    companion object {
        /** Ends the open window. */
        const val ACTION_END = "end"
    }
}

/** Opens a sync window when Android considers it a good time. It is short, as Android can stop jobs after 10 minutes. */
class SyncJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val app = P2pSyncApp.of(this)
        app.scope.launch(Dispatchers.IO) {
            try {
                SyncScheduler.runWindow(app, canBeLong = false)
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        // the service could have replaced the window in the meantime
        syncWindow(P2pSyncApp.of(this))?.cancelShort()
        return false
    }
}

private fun cancelWindow(app: P2pSyncApp) {
    syncWindow(app)?.cancel()
}

private fun syncWindow(app: P2pSyncApp) =
    (app.deviceState.value as? P2pSyncApp.DeviceState.Ready)?.device?.syncWindow
