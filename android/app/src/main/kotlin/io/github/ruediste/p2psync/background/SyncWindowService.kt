package io.github.ruediste.p2psync.background

import android.app.Service
import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import com.github.ruediste.p2psync.sync.SyncWindowRules
import io.github.ruediste.p2psync.P2pSyncApp
import io.github.ruediste.p2psync.platform.Notifications
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Keeps the process and the phone running during a sync window. */
class SyncWindowService : Service() {
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(Notifications.SYNC_ID, Notifications.sync(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        if (job?.isActive == true)
            return START_NOT_STICKY
        val app = P2pSyncApp.of(this)
        val lock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "p2psync:window")
        lock.acquire(SyncWindowRules.MAX_DURATION.plusMinutes(1).toMillis())
        job = app.scope.launch(Dispatchers.IO) {
            try {
                SyncScheduler.runWindow(app)
            } finally {
                if (lock.isHeld)
                    lock.release()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    /** The time Android allows per day has been used up, for example by several updates of the clock. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        cancelWindow(P2pSyncApp.of(this))
        stopSelf()
    }
}

/** Opens a sync window when Android considers it a good time. */
class SyncJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val app = P2pSyncApp.of(this)
        app.scope.launch(Dispatchers.IO) {
            try {
                SyncScheduler.runWindow(app)
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        cancelWindow(P2pSyncApp.of(this))
        return false
    }
}

private fun cancelWindow(app: P2pSyncApp) {
    (app.deviceState.value as? P2pSyncApp.DeviceState.Ready)?.device?.syncWindow?.cancel()
}
