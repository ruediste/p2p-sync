package com.github.ruediste.p2psync.sync;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.DeviceNetwork;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.profile.ProfileProofProtocol;
import com.github.ruediste.p2psync.util.AppThreads;

/**
 * Notifies the other devices hosting a sync unit when it has changed, so
 * they retrieve the changes at once instead of in their next cycle. Applies to
 * local changes and to those merged from other devices. Independent of
 * {@link SyncAppCtrl}, so a running transfer does not delay the notifications.
 */
public final class SyncNotificationAppCtrl {
    private static final Logger LOG = LoggerFactory.getLogger(SyncNotificationAppCtrl.class);
    /** Changes within this time are combined. */
    private static final long DELAY_NANOS = TimeUnit.MILLISECONDS.toNanos(500);

    private final Device device;
    private final DeviceNetwork network;
    private final SyncService service;
    private final ProfileProofProtocol profileProofs;
    private final UnitChangedProtocol protocol;
    private final Consumer<Device> changedListener = ignored -> changed();
    private final Thread thread;
    /**
     * The clocks of all sync units when the other devices were notified. Only used by
     * the thread.
     */
    private Map<FullGuid, Map<ParticipantId, Long>> notified;

    // guarded by this
    private boolean changed;
    private boolean stopped;
    /**
     * The units for which a peer has to be notified. Contains a peer as long as a thread
     * is sending notifications to it.
     */
    private final Map<PeerId, Map<FullGuid, Notification>> pending = new HashMap<>();

    /**
     * @param clocks those which caused the notification. Later ones cause another one, and
     *               would be sent twice if they were used already
     */
    private record Notification(Connection connection, Map<ParticipantId, Long> clocks) {
    }

    public SyncNotificationAppCtrl(Device device, DeviceNetwork network, SyncService service,
            ProfileProofProtocol profileProofs, UnitChangedProtocol protocol) {
        this.device = device;
        this.network = network;
        this.service = service;
        this.profileProofs = profileProofs;
        this.protocol = protocol;
        thread = AppThreads.unstarted("sync-notification", this::run);
    }

    public void start() {
        device.changed.addListener(changedListener);
        notified = service.receivedClocks();
        thread.start();
    }

    public synchronized void stop() {
        device.changed.removeListener(changedListener);
        stopped = true;
        notifyAll();
    }

    /**
     * Waits a moment for the thread to end. It does not access the device after the
     * device was closed.
     */
    public void awaitStopped() {
        try {
            thread.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private synchronized void changed() {
        changed = true;
        notifyAll();
    }

    private synchronized boolean isStopped() {
        return stopped;
    }

    private void run() {
        while (awaitChange()) {
            try {
                notifyPeers();
            } catch (RuntimeException e) {
                if (!isStopped())
                    LOG.warn("Notifying other devices failed", e);
            }
        }
    }

    /**
     * Waits for a change and then for a moment, to combine it with others. Returns
     * false if stopped.
     */
    private synchronized boolean awaitChange() {
        try {
            while (!changed && !stopped)
                wait();
            long end = System.nanoTime() + DELAY_NANOS;
            long remaining;
            while (!stopped && (remaining = end - System.nanoTime()) > 0)
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
        } catch (InterruptedException e) {
            return false;
        }
        changed = false;
        return !stopped;
    }

    private void notifyPeers() {
        var current = service.receivedClocks();
        // not every change of the device adds an operation
        var changedUnits = current.keySet().stream()
                .filter(unit -> !current.get(unit).equals(notified.get(unit))).toList();
        notified = current;
        for (Connection connection : network.connections()) {
            for (FullGuid unit : changedUnits)
                notify(unit, new Notification(connection, current.get(unit)));
        }
    }

    private synchronized void notify(FullGuid unit, Notification notification) {
        PeerId peer = notification.connection.secureSession().getRemoteId();
        var units = pending.get(peer);
        if (units == null) {
            units = new HashMap<>();
            pending.put(peer, units);
            AppThreads.start("sync-notification-peer", () -> sendPending(peer));
        }
        units.put(unit, notification);
    }

    /**
     * Sends one notification after the other. Changes in the meantime lead to
     * another one.
     */
    private void sendPending(PeerId peer) {
        while (true) {
            Map.Entry<FullGuid, Notification> next;
            synchronized (this) {
                var units = pending.get(peer).entrySet().iterator();
                if (stopped || !units.hasNext()) {
                    pending.remove(peer);
                    return;
                }
                var entry = units.next();
                next = Map.entry(entry.getKey(), entry.getValue());
                units.remove();
            }
            try {
                var connection = next.getValue().connection;
                // The unit might have been removed. The profiles can have changed, so the proofs
                // made when connecting are not sufficient
                if (service.receivedClocks().containsKey(next.getKey()) && !profileProofs.hostedProfiles(connection,
                        service.notifiedProfiles(next.getKey()))
                        .isEmpty())
                    protocol.send(connection, next.getKey(), next.getValue().clocks);
            } catch (RuntimeException e) {
                // the peer retrieves the changes in its next cycle
                if (!isStopped())
                    LOG.debug("Notifying peer {} failed", peer, e);
            }
        }
    }
}
