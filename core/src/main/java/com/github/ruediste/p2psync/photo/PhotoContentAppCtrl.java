package com.github.ruediste.p2psync.photo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.DeviceNetwork;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.photo.PhotoContentService.Missing;
import com.github.ruediste.p2psync.photo.PhotoTransferService.InvalidContentException;
import com.github.ruediste.p2psync.photo.PhotoTransferService.TransferObserver;
import com.github.ruediste.p2psync.profile.ProfileProofProtocol;
import com.github.ruediste.p2psync.sync.SyncProblem;
import com.github.ruediste.p2psync.sync.SyncProblems;
import com.github.ruediste.p2psync.util.AppThreads;
import com.github.ruediste.p2psync.util.LoggedError;

/**
 * Decides when full files are retrieved from which device, see {@code doc/photos.md}. A
 * single thread examines the libraries which have changed, and then retrieves what is
 * missing from one device after the other. The display previews for viewing are
 * retrieved at once, by the thread requesting them.
 */
public final class PhotoContentAppCtrl {
    private static final Logger LOG = LoggerFactory.getLogger(PhotoContentAppCtrl.class);
    private static final long INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(5);
    private static final long BIN_INTERVAL_NANOS = TimeUnit.HOURS.toNanos(1);
    private static final int PREVIEWS_PER_REQUEST = 50;
    /** Several changes often follow each other. */
    private static final long CHANGE_DELAY_NANOS = TimeUnit.MILLISECONDS.toNanos(200);

    /**
     * A transfer of photo files which is running.
     *
     * @param bytes what has been received
     */
    public record Transfer(PeerId peer, long bytes) {
    }

    private final Device device;
    private final DeviceNetwork network;
    private final ProfileProofProtocol profileProofs;
    private final PhotoContentProtocol protocol;
    private final PhotoTransferService transfers;
    private final Thread thread;
    private final Consumer<Device> changedListener = ignored -> deviceChanged();

    /** Only used by the thread. */
    private long nextBinMaintenanceAt = System.nanoTime();

    // guarded by this
    private boolean stopped;
    /** The libraries whose operations have been merged. */
    private final Set<FullGuid> merged = new HashSet<>();
    private boolean requested = true;
    private boolean contentRequested = true;
    private long nextAt = System.nanoTime();
    private final SyncProblems problems = new SyncProblems(true, SyncProblems.RETRY_DELAY);
    /** The peer used at the moment, {@code null} if there is none. */
    private PeerId transferPeer;
    private long transferBytes;
    /** The previews a device could not supply since it has been connected. */
    private final Map<PeerId, Set<PhotoHash>> unavailablePreviews = new HashMap<>();

    public PhotoContentAppCtrl(Device device, DeviceNetwork network, ProfileProofProtocol profileProofs,
            PhotoContentProtocol protocol, PhotoTransferService transfers) {
        this.device = device;
        this.network = network;
        this.profileProofs = profileProofs;
        this.protocol = protocol;
        this.transfers = transfers;
        thread = AppThreads.unstarted("photos", this::run);
    }

    /** Also examines all libraries, as the application could have been closed before. */
    public void start() {
        units().forEach(unit -> merged(unit.id));
        device.changed.addListener(changedListener);
        thread.start();
    }

    public void stop() {
        device.changed.removeListener(changedListener);
        synchronized (this) {
            stopped = true;
            notifyAll();
        }
    }

    /** See {@link com.github.ruediste.p2psync.sync.SyncAppCtrl#awaitStopped()}. */
    public void awaitStopped() {
        try {
            thread.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private synchronized boolean isStopped() {
        return stopped;
    }

    // ------------------------------------------------------------------
    // Events
    // ------------------------------------------------------------------

    /** Has to be called after operations of a unit have been merged. */
    public synchronized void merged(FullGuid unit) {
        merged.add(unit);
        request();
    }

    /** What the device keeps, or the libraries, could have changed. */
    private synchronized void deviceChanged() {
        requested = true;
        notifyAll();
    }

    /** Has to be called when a device was discovered or connected. */
    public synchronized void peerAvailable(PeerId peer) {
        problems.retry(peer);
        unavailablePreviews.remove(peer);
        request();
    }

    /** Also uses the peers which are skipped at the moment. */
    public synchronized void syncNow() {
        problems.retryAll();
        request();
    }

    private void request() {
        requested = true;
        contentRequested = true;
        notifyAll();
    }

    // ------------------------------------------------------------------
    // Viewing
    // ------------------------------------------------------------------

    /**
     * The display preview of a photo as JPEG file, from this device or another one. Blocks
     * until it is available. {@code null} if no device can supply it.
     */
    byte[] displayPreview(PhotoSyncUnit unit, PhotoEntry photo) {
        byte[] local = device.photoContents.displayPreview(photo.format(), photo.fullHash(), null);
        if (local != null)
            return local;
        for (var peer : network.peers()) {
            if (isSkipped(peer))
                continue;
            try {
                var connection = network.connect(peer);
                if (!hosts(connection, unit))
                    continue;
                byte[] preview = transfers.retrievePreview(connection, protocol, unit, photo.fullHash());
                if (preview != null)
                    return preview;
            } catch (RuntimeException e) {
                LOG.info("Retrieving a preview from peer {} failed: {}", peer, new LoggedError(e));
                // could be reachable, so it is tried again when viewing the next one
                if (e instanceof InvalidContentException)
                    skip(peer, SyncProblem.Kind.INVALID_DATA, e);
            }
        }
        return null;
    }

    /**
     * Retrieves the full file of a photo from any other device. Blocks until this has been
     * completed.
     *
     * @param observer decides whether to continue
     * @return {@code null} if no device can supply it, or if stopped
     */
    PhotoFullFile retrieveFullFile(PhotoSyncUnit unit, PhotoEntry photo, TransferObserver observer) {
        for (var peer : network.peers()) {
            if (observer.isStopped())
                return null;
            if (isSkipped(peer))
                continue;
            try {
                var connection = network.connect(peer);
                if (!hosts(connection, unit))
                    continue;
                var writer = transfers.retrieveForViewing(connection, protocol, unit, photo.fullHash(),
                        photo.fullSize(), observer);
                if (writer != null)
                    return new PhotoFullFile(writer.data(),
                            () -> device.photoContents.completeViewed(unit, photo.fullHash(), writer));
            } catch (RuntimeException e) {
                if (observer.isStopped())
                    return null;
                LOG.info("Retrieving a photo from peer {} failed: {}", peer, new LoggedError(e));
                if (e instanceof InvalidContentException)
                    skip(peer, SyncProblem.Kind.INVALID_DATA, e);
            }
        }
        return null;
    }

    private boolean hosts(Connection connection, PhotoSyncUnit unit) {
        return !profileProofs.hostedProfiles(connection, device.read(unit::accessProfiles)).isEmpty();
    }

    // ------------------------------------------------------------------
    // Thread
    // ------------------------------------------------------------------

    private void run() {
        while (awaitRequest()) {
            try {
                maintainBin();
                boolean changed = compare();
                if (changed || takeContentRequest())
                    retrieve();
            } catch (RuntimeException | OutOfMemoryError e) {
                if (isStopped() || device.haltedBy() != null || device.isClosed())
                    return;
                LOG.warn("Processing the photos failed", e);
            }
        }
    }

    private void maintainBin() {
        if (nextBinMaintenanceAt - System.nanoTime() > 0)
            return;
        nextBinMaintenanceAt = System.nanoTime() + BIN_INTERVAL_NANOS;
        device.photos.maintainBin();
    }

    private synchronized boolean awaitRequest() {
        try {
            while (!stopped && !requested && nextAt - System.nanoTime() > 0)
                TimeUnit.NANOSECONDS.timedWait(this, nextAt - System.nanoTime());
            if (requested && !stopped)
                TimeUnit.NANOSECONDS.timedWait(this, CHANGE_DELAY_NANOS);
        } catch (InterruptedException e) {
            return false;
        }
        if (!requested)
            contentRequested = true;
        requested = false;
        // those which are due already are not used if they are not needed
        var skipped = network.peers().stream().filter(problems::isSkipped).collect(Collectors.toSet());
        nextAt = System.nanoTime() + Math.min(INTERVAL_NANOS, problems.nanosUntilDue(skipped));
        return !stopped;
    }

    private synchronized boolean takeContentRequest() {
        boolean result = contentRequested;
        contentRequested = false;
        return result;
    }

    /** The libraries come first, so they take precedence. */
    private List<PhotoSyncUnit> units() {
        return device.read(() -> device.allPhotoUnits().toList());
    }

    /** What decides which files are needed. */
    private record Needs(PhotoKeep keep, boolean oneOtherDevice, PhotoPreviews previews) {
    }

    private final Map<PhotoSyncUnit, Needs> examined = new HashMap<>();

    private Needs needs(PhotoSyncUnit unit) {
        return new Needs(unit.keep(), device.photoContents.isOneOtherDevice(unit), 
                device.photoSources().settings(unit.id).previews());
    }

    /** Returns whether other full files could be needed. */
    private boolean compare() {
        device.photoContents.releaseRemovedUnits();
        var units = units();
        examined.keySet().retainAll(units);
        boolean result = false;
        for (var unit : units) {
            var needs = device.read(() -> unit.canRecord() ? needs(unit) : null);
            boolean wasMerged;
            synchronized (this) {
                wasMerged = merged.remove(unit.id);
            }
            if (!wasMerged && java.util.Objects.equals(needs, examined.get(unit)))
                continue;
            device.photoContents.compare(unit);
            examined.put(unit, needs);
            result = true;
        }
        return result;
    }

    // ------------------------------------------------------------------
    // Status
    // ------------------------------------------------------------------

    /** The running transfer, empty if nothing has been received yet. Not for viewing. */
    public synchronized Optional<Transfer> transfer() {
        return transferPeer == null || transferBytes == 0 ? Optional.empty()
                : Optional.of(new Transfer(transferPeer, transferBytes));
    }

    /** The problem with the files of a peer, {@code null} if there is none. */
    public synchronized SyncProblem problem(PeerId peer) {
        return problems.problem(peer);
    }

    private synchronized void startTransfer(PeerId peer) {
        transferPeer = peer;
        transferBytes = 0;
    }

    private synchronized boolean isSkipped(PeerId peer) {
        return problems.isSkipped(peer);
    }

    private void failed(PeerId peer, boolean connected, RuntimeException e) {
        skip(peer, e instanceof InvalidContentException ? SyncProblem.Kind.INVALID_DATA
                : connected ? SyncProblem.Kind.TRANSFER_FAILED : SyncProblem.Kind.UNREACHABLE, e);
    }

    /** Also if there is nothing to retrieve. */
    private synchronized void succeeded(PeerId peer) {
        problems.succeeded(peer);
    }

    private synchronized void skip(PeerId peer, SyncProblem.Kind kind, RuntimeException e) {
        if (!network.peers().contains(peer)) {
            problems.forget(peer);
            return;
        }
        problems.skip(peer, kind, e);
        nextAt = Math.min(nextAt - System.nanoTime(), problems.nanosUntilDue(Set.of(peer))) + System.nanoTime();
        notifyAll();
    }

    private final TransferObserver observer = new TransferObserver() {
        @Override
        public boolean isStopped() {
            // the transfer continues in the next window
            return PhotoContentAppCtrl.this.isStopped() || device.photoContents.windowLimit.isReached();
        }

        @Override
        public void received(long bytes) {
            device.photoContents.windowLimit.add(bytes);
            synchronized (PhotoContentAppCtrl.this) {
                transferBytes += bytes;
            }
        }
    };

    private void retrieve() {
        synchronized (this) {
            problems.retain(network.peers());
        }
        boolean complete = true;
        for (var unit : units()) {
            var missing = new ArrayList<>(adopt(unit, device.photoContents.missing(unit)));
            var tooLarge = missing.stream().filter(item -> !device.photoContents.hasSpaceFor(unit, item.size())).toList();
            device.photoContents.setNoSpace(unit, !tooLarge.isEmpty());
            missing.removeAll(tooLarge);
            for (var peer : network.peers()) {
                if (missing.isEmpty() || observer.isStopped())
                    break;
                if (!isSkipped(peer))
                    missing = new ArrayList<>(retrieve(peer, unit, missing));
            }
            complete &= missing.isEmpty();
        }
        // only when all full files are available
        for (var unit : units())
            complete &= retrievePreviews(unit);
        // otherwise, they would remain until further photos are added
        if (complete)
            synchronized (this) {
                problems.clear();
            }
    }

    /** Returns whether none is missing. */
    private boolean retrievePreviews(PhotoSyncUnit unit) {
        var missing = device.photoContents.missingPreviews(unit);
        for (var peer : network.peers()) {
            if (missing.isEmpty() || observer.isStopped())
                break;
            if (isSkipped(peer))
                continue;
            Set<PhotoHash> unavailable;
            synchronized (this) {
                unavailable = unavailablePreviews.computeIfAbsent(peer, ignored -> new HashSet<>());
            }
            var requested = missing.stream().filter(hash -> !unavailable.contains(hash)).toList();
            boolean connected = false;
            try {
                var connection = network.connect(peer);
                connected = true;
                if (!hosts(connection, unit)) {
                    succeeded(peer);
                    continue;
                }
                startTransfer(peer);
                for (int i = 0; i < requested.size() && !observer.isStopped(); i += PREVIEWS_PER_REQUEST)
                    unavailable.addAll(transfers.retrievePreviewsInAdvance(connection, protocol, unit, requested
                            .subList(i, Math.min(requested.size(), i + PREVIEWS_PER_REQUEST)), observer));
                succeeded(peer);
            } catch (RuntimeException e) {
                if (isStopped())
                    return false;
                LOG.info("Retrieving previews from peer {} failed: {}", peer, new LoggedError(e));
                failed(peer, connected, e);
            } finally {
                startTransfer(null);
            }
            missing = device.photoContents.missingPreviews(unit);
        }
        return missing.isEmpty();
    }

    private List<Missing> adopt(PhotoSyncUnit unit, List<Missing> missing) {
        var adopted = missing.stream().filter(item -> device.photoContents.adopt(unit, item.fullHash())).toList();
        for (int i = 0; i < adopted.size(); i += PhotoSyncUnit.MAX_HASHES)
            device.photoContents.recordHoldings(unit, adopted.subList(i, Math.min(adopted.size(),
                    i + PhotoSyncUnit.MAX_HASHES)).stream().map(Missing::fullHash).toList());
        return missing.stream().filter(item -> !adopted.contains(item)).toList();
    }

    /** Returns what the peer did not have. */
    private List<Missing> retrieve(PeerId peer, PhotoSyncUnit unit, List<Missing> missing) {
        var remaining = new ArrayList<Missing>();
        int position = 0;
        boolean connected = false;
        try {
            var connection = network.connect(peer);
            connected = true;
            if (!hosts(connection, unit)) {
                succeeded(peer);
                return missing;
            }
            startTransfer(peer);
            while (position < missing.size() && !observer.isStopped()) {
                var items = nextItems(unit, missing.subList(position, missing.size()));
                if (items.isEmpty())
                    break; // no space, or the limit of the window
                remaining.addAll(transfers.retrieve(connection, protocol, unit, items, observer));
                position += items.size();
            }
            succeeded(peer);
        } catch (RuntimeException e) {
            if (isStopped())
                return List.of();
            if (observer.isStopped())
                return missing;
            LOG.info("Retrieving photos from peer {} failed: {}", peer, new LoggedError(e));
            LOG.debug("Retrieving photos from peer {} failed", peer, e);
            failed(peer, connected, e);
            synchronized (this) {
                contentRequested = true;
            }
            // some of them can have been received
            return device.photoContents.missing(unit);
        } finally {
            startTransfer(null);
        }
        remaining.addAll(missing.subList(position, missing.size()));
        return remaining;
    }

    /** Limited by the free space, and what can still be transferred in this window. */
    private List<Missing> nextItems(PhotoSyncUnit unit, List<Missing> missing) {
        long bytes = 0;
        long limit = device.photoContents.windowLimit.remaining();
        for (int i = 0; i < missing.size() && i < PhotoTransferService.MAX_ITEMS; i++) {
            // the last one is continued in the next window
            if (bytes >= limit)
                return missing.subList(0, i);
            bytes += missing.get(i).size();
            if (!device.photoContents.hasSpaceFor(unit, bytes))
                return missing.subList(0, i);
        }
        return missing.subList(0, Math.min(missing.size(), PhotoTransferService.MAX_ITEMS));
    }
}
