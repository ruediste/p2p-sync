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
import com.github.ruediste.p2psync.identity.ProfileId
import com.github.ruediste.p2psync.message.Message
import com.github.ruediste.p2psync.profile.PersonNames
import com.github.ruediste.p2psync.profile.PersonNames.Kind
import io.github.ruediste.p2psync.P2pSyncApp
import io.github.ruediste.p2psync.PhoneDevice
import io.github.ruediste.p2psync.R
import io.github.ruediste.p2psync.background.SyncWindowService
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

    /**
     * Shown during a sync window, as required by Android.
     *
     * @param connected see [com.github.ruediste.p2psync.status.StatusService.connected]
     */
    fun sync(context: Context, connected: List<String>): Notification = NotificationCompat.Builder(context, SYNC)
        .setSmallIcon(R.drawable.ic_sync)
        .setContentTitle(context.getString(R.string.sync_running))
        .setContentText(if (connected.isEmpty()) context.getString(R.string.sync_searching)
            else context.getString(R.string.sync_connected, connected.joinToString(", ")))
        .addAction(0, context.getString(R.string.sync_end), PendingIntent.getService(context, 0,
            Intent(context, SyncWindowService::class.java).setAction(SyncWindowService.ACTION_END),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        // Android would delay it otherwise, so it could not be ended
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .setOnlyAlertOnce(true)
        .setContentIntent(open(context, null))
        .setOngoing(true)
        .build()

    /** @param senders of the unread messages, the latest first */
    fun messages(context: Context, profile: ProfileId, profileName: String, senders: List<String>, unread: Int, alert: Boolean):
            Notification = NotificationCompat.Builder(context, MESSAGES)
        .setSmallIcon(R.drawable.ic_mail)
        .setContentTitle(context.resources.getQuantityString(R.plurals.new_messages, unread, unread))
        .setContentText(context.getString(R.string.new_messages_from, senders.joinToString(", ")))
        .setSubText(profileName)
        .setNumber(unread)
        .setOnlyAlertOnce(!alert)
        .setAutoCancel(true)
        .setCategory(NotificationCompat.CATEGORY_MESSAGE)
        .setContentIntent(open(context, profile))
        .build()

    /** The recipient has blocked the profile, and wants them to know. */
    fun notDelivered(context: Context, profile: ProfileId, profileName: String, recipient: String): Notification =
        NotificationCompat.Builder(context, MESSAGES)
            .setSmallIcon(R.drawable.ic_mail)
            .setContentTitle(context.getString(R.string.not_delivered_title, recipient))
            .setContentText(context.getString(R.string.not_delivered, recipient))
            .setSubText(profileName)
            .setAutoCancel(true)
            .setContentIntent(open(context, profile))
            .build()

    private fun open(context: Context, profile: ProfileId?): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
        if (profile != null)
            intent.putExtra(MainActivity.EXTRA_PROFILE, profile.hex())
        return PendingIntent.getActivity(context, profile?.hashCode() ?: 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    fun arePermitted(context: Context) =
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
}

/**
 * Tells the user about unread messages, one notification per profile. It disappears when the messages
 * are read, also on another device. Messages which were not delivered have a notification each.
 */
class MessageNotifier(private val app: P2pSyncApp, private val phone: PhoneDevice) {
    private val manager = app.getSystemService(NotificationManager::class.java)

    fun start() {
        phone.device.messages.messageRejected.addListener { message ->
            app.scope.launch(Dispatchers.IO) {
                try {
                    notDelivered(message)
                } catch (e: RuntimeException) {
                    android.util.Log.w(P2pSyncApp.TAG, "Could not notify about a message", e)
                }
            }
        }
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

    /** Called once for each message, on the device which was told by the recipient. */
    private fun notDelivered(message: Message) {
        // the user sees it in the conversation
        if (MainActivity.isVisible && MainActivity.shownConversation == message.recipient() || !Notifications.arePermitted(app))
            return
        val device = phone.device
        val profile = device.localProfiles().find { it.id() == message.sender() } ?: return
        val name = device.reading { PersonNames(device.profileSyncUnit(profile.id())).get(message.recipient()).name() }
        manager.notify("notDelivered-" + message.key().messageId().hex(), 0,
            Notifications.notDelivered(app, profile.id(), profile.config().profileName, name))
    }

    private class Unread(val count: Int, val senders: List<String>, val latest: Long)

    private fun update() {
        val device = phone.device
        for (profile in device.localProfiles()) {
            val unread = device.reading {
                val unit = device.findProfileSyncUnit(profile.id()) ?: return@reading null
                val count = unit.messages.unreadCount()
                val messages = if (count == 0) emptyList() else unit.messages.inbox(null, 30).filter { !it.read() }
                val names = PersonNames(unit)
                Unread(count, messages.map { it.message().sender() }.distinct().take(3)
                    .map { person ->
                        val name = names.get(person)
                        if (name.kind() == Kind.NOT_IN_CONTACTS) app.getString(R.string.not_in_contacts, name.name())
                        else name.name()
                    },
                    messages.maxOfOrNull { it.receivedAtMillis() } ?: 0)
            } ?: continue
            val tag = profile.id().hex()
            if (unread.count == 0 || unread.senders.isEmpty()) {
                manager.cancel(tag, 0)
                continue
            }
            val isNew = unread.latest > app.settings.notifiedUntil(profile.id())
            val isShown = manager.activeNotifications.any { it.tag == tag }
            if (isNew)
                app.settings.setNotifiedUntil(profile.id(), unread.latest)
            // while the messages are visible, the user sees them there
            if (MainActivity.isVisible || !Notifications.arePermitted(app) || !isNew && !isShown)
                continue
            manager.notify(tag, 0, Notifications.messages(app, profile.id(), profile.config().profileName, unread.senders,
                unread.count, isNew))
        }
    }
}
