package io.github.ruediste.p2psync.background

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.PowerManager
import android.util.Log
import com.github.ruediste.p2psync.sync.SyncWindowRules
import io.github.ruediste.p2psync.P2pSyncApp
import io.github.ruediste.p2psync.R
import io.github.ruediste.p2psync.Settings
import io.github.ruediste.p2psync.platform.WifiMonitor
import io.github.ruediste.p2psync.ui.MainActivity
import java.time.Duration
import java.time.Instant

/**
 * Opens the sync windows, see [SyncWindowRules]. Exact alarms are used to meet other phones. Jobs
 * are only started when it suits Android, so they are used in addition.
 */
object SyncScheduler {
    /** Replaces the exact alarms if they are not permitted. */
    private const val PERIODIC_JOB = 1
    private const val CHARGING_JOB = 2

    fun canUseExactAlarms(context: Context) =
        context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    /** Whether Android allows using the network while the phone is not used for a longer time. */
    fun isExemptFromBatteryOptimization(context: Context) =
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

    fun nextWindow(context: Context): Instant? =
        P2pSyncApp.of(context).settings.syncInterval?.let { SyncWindowRules.next(Instant.now(), it) }

    /** Can be called at any time, replaces what has been scheduled before. */
    fun schedule(context: Context) {
        val alarms = context.getSystemService(AlarmManager::class.java)
        val jobs = context.getSystemService(JobScheduler::class.java)
        val alarm = PendingIntent.getBroadcast(context, 0, Intent(context, SyncAlarmReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val next = nextWindow(context)
        if (next == null) {
            alarms.cancel(alarm)
            jobs.cancelAll()
            return
        }
        val interval = P2pSyncApp.of(context).settings.syncInterval!!
        if (alarms.canScheduleExactAlarms()) {
            try {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.toEpochMilli(), alarm)
                jobs.cancel(PERIODIC_JOB)
            } catch (e: SecurityException) {
                Log.w(P2pSyncApp.TAG, "The permission for exact alarms was revoked", e)
                scheduleJob(context, jobs, PERIODIC_JOB, interval, false)
            }
        } else {
            alarms.cancel(alarm)
            scheduleJob(context, jobs, PERIODIC_JOB, interval, false)
        }
        scheduleJob(context, jobs, CHARGING_JOB, maxOf(interval, Duration.ofHours(1)), true)
    }

    private fun scheduleJob(context: Context, jobs: JobScheduler, id: Int, interval: Duration, charging: Boolean) {
        val existing = jobs.getPendingJob(id)
        // scheduling it again would start the interval from the beginning
        if (existing != null && existing.intervalMillis == interval.toMillis())
            return
        val network = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED).build()
        jobs.schedule(
            JobInfo.Builder(id, ComponentName(context, SyncJobService::class.java))
                .setPeriodic(interval.toMillis())
                .setRequiredNetwork(network)
                .setRequiresCharging(charging)
                .setPersisted(true).build()
        )
    }

    /** Why no window can be opened now, `null` if it can. */
    suspend fun obstacle(app: P2pSyncApp): String? {
        val phone = app.awaitDevice() ?: return app.getString(R.string.window_no_device)
        if (app.getSystemService(PowerManager::class.java).isPowerSaveMode)
            return app.getString(R.string.window_battery_saver)
        phone.wifi.update()
        return when (phone.wifi.status.value) {
            WifiMonitor.Status.AVAILABLE -> null
            WifiMonitor.Status.NOT_CONNECTED -> app.getString(R.string.network_not_connected)
            WifiMonitor.Status.METERED -> app.getString(R.string.network_metered)
            WifiMonitor.Status.NOT_PERMITTED -> app.getString(R.string.network_not_permitted)
        }
    }

    /**
     * Opens a window and waits until it is over. Records the result, also if it is skipped.
     *
     * @param canBeLong whether the process keeps running for a long window while the phone is charging
     * @param isCancelled whether the user has ended the window before it was opened
     */
    suspend fun runWindow(app: P2pSyncApp, canBeLong: Boolean, isCancelled: () -> Boolean = { false }) {
        if (MainActivity.isVisible)
            return // the network is running already
        val obstacle = obstacle(app)
        val phone = app.awaitDevice()
        if (obstacle != null || phone == null) {
            val now = Instant.now()
            app.settings.addWindow(Settings.Window(now, now, 0, obstacle))
            return
        }
        if (isCancelled())
            return
        val history = app.settings.windows().map { SyncWindowRules.Period(it.start, it.end) }
        // null if one is open already, or the time per day has been used up
        val result = (if (canBeLong) phone.syncWindow.run(history) { phone.isCharging }
        else phone.syncWindow.runShort(history)) ?: return
        app.settings.addWindow(
            Settings.Window(result.period().start(), result.period().end(), result.peers(), result.problem())
        )
    }
}
