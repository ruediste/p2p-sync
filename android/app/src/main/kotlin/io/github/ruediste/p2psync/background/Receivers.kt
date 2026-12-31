package io.github.ruediste.p2psync.background

import android.annotation.SuppressLint
import android.app.ForegroundServiceStartNotAllowedException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import io.github.ruediste.p2psync.P2pSyncApp
import io.github.ruediste.p2psync.ui.MainActivity

/** Opens a sync window when its time has come. */
class SyncAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        SyncScheduler.schedule(context)
        // could have been switched off in the meantime. The network is running already if the app is visible
        if (P2pSyncApp.of(context).settings.syncInterval == null || MainActivity.isVisible)
            return
        try {
            context.startForegroundService(Intent(context, SyncWindowService::class.java))
        } catch (e: ForegroundServiceStartNotAllowedException) {
            // for example, the permission for exact alarms was revoked
            Log.w(P2pSyncApp.TAG, "No sync window can be opened", e)
        }
    }
}

/** Alarms are lost in these cases. Only sets the next one, as no service must be started here. */
class RescheduleReceiver : BroadcastReceiver() {
    // other apps could cause it as well, which has no effect
    @SuppressLint("UnsafeProtectedBroadcastReceiver")
    override fun onReceive(context: Context, intent: Intent) = SyncScheduler.schedule(context)
}
