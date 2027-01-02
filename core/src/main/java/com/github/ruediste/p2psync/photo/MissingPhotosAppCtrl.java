package com.github.ruediste.p2psync.photo;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.util.AppThreads;

/**
 * Keeps the results of the {@link MissingPhotosService}, as examining a large library takes a
 * moment. They are only determined while somebody is asking for them, and only after changes.
 */
public final class MissingPhotosAppCtrl {
    private static final Logger LOG = LoggerFactory.getLogger(MissingPhotosAppCtrl.class);
    /** While photos are being transferred, there are changes all the time. */
    private static final long MIN_INTERVAL_NANOS = Duration.ofSeconds(5).toNanos();
    /** Files become overdue without any changes. */
    private static final long MAX_AGE_NANOS = Duration.ofMinutes(10).toNanos();

    private static final class Result {
        Map<ParticipantId, MissingPhotos> missing = Map.of();
        /** Whether there were changes since the start of the last examination. */
        boolean outdated = true;
        boolean running;
        /** When the last examination was completed. */
        Long completedAt;
    }

    private final Device device;
    private final MissingPhotosService service;
    private final long minIntervalNanos;

    // guarded by this
    private final Map<ProfileId, Result> results = new HashMap<>();

    public MissingPhotosAppCtrl(Device device, MissingPhotosService service) {
        this(device, service, MIN_INTERVAL_NANOS);
    }

    /** With another minimum interval, for tests. */
    MissingPhotosAppCtrl(Device device, MissingPhotosService service, long minIntervalNanos) {
        this.device = device;
        this.minIntervalNanos = minIntervalNanos;
        this.service = service;
        device.changed.addListener(ignored -> changed());
    }

    private synchronized void changed() {
        results.values().forEach(result -> result.outdated = true);
    }

    /**
     * The latest result, which is updated in the background if necessary. Does not wait for it,
     * so it is empty at first.
     */
    public synchronized Map<ParticipantId, MissingPhotos> missing(ProfileId profile) {
        var result = results.computeIfAbsent(profile, key -> new Result());
        long age = result.completedAt == null ? Long.MAX_VALUE : System.nanoTime() - result.completedAt;
        if (!result.running && (result.outdated ? age > minIntervalNanos : age > MAX_AGE_NANOS)) {
            result.running = true;
            result.outdated = false;
            AppThreads.start("missing-photos", () -> update(profile, result));
        }
        return result.missing;
    }

    private void update(ProfileId profile, Result result) {
        Map<ParticipantId, MissingPhotos> missing = null;
        try {
            missing = service.missing(profile, System.currentTimeMillis());
        } catch (RuntimeException e) {
            if (!device.isClosed() && device.haltedBy() == null)
                LOG.warn("Determining the missing photos failed", e);
        }
        synchronized (this) {
            if (missing != null)
                result.missing = missing;
            result.running = false;
            result.completedAt = System.nanoTime();
        }
    }
}
