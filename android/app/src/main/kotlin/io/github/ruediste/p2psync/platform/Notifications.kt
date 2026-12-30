package io.github.ruediste.p2psync.platform

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import com.github.ruediste.p2psync.identity.UserId
import io.github.ruediste.p2psync.P2pSyncApp
import io.github.ruediste.p2psync.PhoneDevice
import io.github.ruediste.p2psync.R
import io.github.ruediste.p2psync.reading
import io.github.ruediste.p2psync.ui.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

object Notifications {
    private const val MESSAGES = "messages"
    private const val SYNC = "sync"
    const val SYNC_ID = 1

    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(MESSAGES, context.getString(R.string.channel_messages), NotificationManager.IMPORTANCE_HIGH)
        )
        manager.createNotificationChannel(
            NotificationChannel(SYNC, context.getString(R.string.channel_sync), NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) }
        )
    }

    /** Shown during a sync window, as required by Android. */
    fun sync(context: Context): Notification = NotificationCompat.Builder(context, SYNC)
        .setSmallIcon(R.drawable.ic_sync)
        .setContentTitle(context.getString(R.string.sync_running))
        .setContentIntent(open(context, null))
        .setOngoing(true)
        .build()

    /** @param senders of the unread messages, the latest first */
    fun messages(context: Context, user: UserId, userLabel: String, senders: List<String>, unread: Int, alert: Boolean):
            Notification = NotificationCompat.Builder(context, MESSAGES)
        .setSmallIcon(R.drawable.ic_mail)
        .setContentTitle(context.resources.getQuantityString(R.plurals.new_messages, unread, unread))
        .setContentText(context.getString(R.string.new_messages_from, senders.joinToString(", ")))
        .setSubText(userLabel)
        .setNumber(unread)
        .setOnlyAlertOnce(!alert)
        .setAutoCancel(true)
        .setCategory(NotificationCompat.CATEGORY_MESSAGE)
        .setContentIntent(open(context, user))
        .build()

    private fun open(context: Context, user: UserId?): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
        if (user != null)
            intent.putExtra(MainActivity.EXTRA_USER, user.hex())
        return PendingIntent.getActivity(context, user?.hashCode() ?: 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    fun arePermitted(context: Context) =
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
}

/**
 * Tells the user about unread messages, one notification per user. It disappears when the messages
 * are read, also on another device.
 */
class MessageNotifier(private val app: P2pSyncApp, private val phone: PhoneDevice) {
    private val manager = app.getSystemService(NotificationManager::class.java)

    fun start() {
        app.scope.launch(Dispatchers.IO) {
            phone.version.collect {
                if (phone.device.blockedBy() == null)
                    try {
                        update()
                    } catch (e: RuntimeException) {
                        android.util.Log.w(P2pSyncApp.TAG, "Could not update the notifications", e)
                    }
                delay(500) // there are many changes while synchronizing
            }
        }
    }

    private class Unread(val count: Int, val senders: List<String>, val latest: Long)

    private fun update() {
        val device = phone.device
        for (user in device.localUsers()) {
            val unread = device.reading {
                val unit = device.findUserSyncUnit(user.id()) ?: return@reading null
                val count = unit.messages.unreadCount()
                val messages = if (count == 0) emptyList() else unit.messages.inbox(null, 30).filter { !it.read() }
                val names = unit.contacts.list().filter { it.userId() != null }
                    .associate { it.userId() to it.displayName() }
                Unread(count, messages.map { it.message().sender() }.distinct().take(3)
                    .map { names[it] ?: app.getString(R.string.unknown_user, it.hex().take(8)) },
                    messages.maxOfOrNull { it.receivedAtMillis() } ?: 0)
            } ?: continue
            val tag = user.id().hex()
            if (unread.count == 0 || unread.senders.isEmpty()) {
                manager.cancel(tag, 0)
                continue
            }
            val isNew = unread.latest > app.settings.notifiedUntil(user.id())
            val isShown = manager.activeNotifications.any { it.tag == tag }
            if (isNew)
                app.settings.setNotifiedUntil(user.id(), unread.latest)
            // while the messages are visible, the user sees them there
            if (MainActivity.isVisible || !Notifications.arePermitted(app) || !isNew && !isShown)
                continue
            manager.notify(tag, 0, Notifications.messages(app, user.id(), user.config().userLabel, unread.senders,
                unread.count, isNew))
        }
    }
}
