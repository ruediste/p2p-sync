package com.github.ruediste.p2psync.adddevice;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.adddevice.AddDeviceChannel.Canceled;
import com.github.ruediste.p2psync.adddevice.PinExchange.InvalidExchangeException;
import com.github.ruediste.p2psync.adddevice.PinExchange.Role;
import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.DeviceNetwork;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.proto.AddDevice.AccessKeyTransferProto;
import com.github.ruediste.p2psync.proto.AddDevice.AddDeviceEndProto;
import com.github.ruediste.p2psync.proto.AddDevice.AddDeviceMessageProto;
import com.github.ruediste.p2psync.proto.AddDevice.AddDeviceMessageProto.ContentCase;
import com.github.ruediste.p2psync.proto.AddDevice.PinRound1Proto;
import com.github.ruediste.p2psync.util.AppThreads;
import com.github.ruediste.p2psync.util.Event;
import com.google.protobuf.ByteString;

/**
 * The device which has a profile the user wants to use on another device. It finds
 * the devices waiting for this, shows a PIN, and sends the access key once the PIN was
 * entered on the other device. See {@code doc/add-device.md}.
 */
public final class AddDeviceAppCtrl {
    private static final Logger LOG = LoggerFactory.getLogger(AddDeviceAppCtrl.class);
    /** Of the same PIN. */
    public static final int MAX_ENTRIES = 3;
    private static final long SEARCH_INTERVAL_MILLIS = 2000;
    private static final long START_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(20);
    /** Limits the effort if somebody creates lots of devices. */
    private static final int MAX_SHOWN_DEVICES = 50;

    /** What to show to the user. */
    public sealed interface State {
    }

    public record Idle() implements State {
    }

    /** The user can select one of the devices. */
    public record Searching(List<WaitingDevice> devices) implements State {
        public Searching {
            devices = List.copyOf(devices);
        }
    }

    public record Connecting(WaitingDevice device) implements State {
    }

    /** The PIN has to be entered on the other device. */
    public record ShowPin(WaitingDevice device, String pin, Instant expires, int wrongEntries) implements State {
    }

    /** The PIN was right, and the other device has the access key. */
    public record Added(WaitingDevice device) implements State {
    }

    /** The PIN is not valid anymore. */
    public record Failed(WaitingDevice device, AddDeviceProblem problem) implements State {
    }

    /** Triggered on any thread when {@link #state()} has changed. */
    public final Event<AddDeviceAppCtrl> changed = new Event<>();

    private final Device device;
    private final Duration pinValidity;

    // guarded by this
    private State state = new Idle();
    /** Identifies the running activity. An earlier one must not change the state. */
    private Object activity;
    /** To the new device, {@code null} if there is none. */
    private AddDeviceChannel channel;

    /** @param pinValidity how long the PIN can be entered */
    public AddDeviceAppCtrl(Device device, Duration pinValidity) {
        this.device = device;
        this.pinValidity = pinValidity;
        device.closing.addListener(ignored -> stop());
    }

    public synchronized State state() {
        return state;
    }

    private void begin(Object newActivity, State newState) {
        synchronized (this) {
            if (channel != null)
                channel.add(new Canceled());
            channel = null;
            activity = newActivity;
            state = newState;
        }
        changed.trigger(this);
    }

    private boolean set(Object current, State newState) {
        synchronized (this) {
            if (activity != current)
                return false;
            if (state.equals(newState))
                return true;
            state = newState;
        }
        changed.trigger(this);
        return true;
    }

    private synchronized boolean isCurrent(Object current) {
        return activity == current;
    }

    /** Ends the search or the attempt. */
    public void stop() {
        begin(null, new Idle());
    }

    // ------------------------------------------------------------------
    // Finding the devices
    // ------------------------------------------------------------------

    /** Finds the waiting devices until one of them is selected. */
    public void startSearching() {
        var search = new Search();
        begin(search, new Searching(List.of()));
        AppThreads.start("add-device-search", search::run);
    }

    private final class Search {
        // guarded by this
        private final Map<String, WaitingDevice> found = new TreeMap<>();
        private final Set<PeerId> asked = new HashSet<>();

        private void run() {
            try {
                while (isCurrent(this)) {
                    DeviceNetwork network = device.network();
                    Set<PeerId> peers = network == null ? Set.of() : network.peers();
                    synchronized (this) {
                        found.values().removeIf(waiting -> !peers.contains(waiting.id()));
                        for (PeerId peer : peers)
                            // it can take a while until one of them answers
                            if (asked.size() < MAX_SHOWN_DEVICES && asked.add(peer))
                                AppThreads.start("add-device-request", () -> ask(network, peer));
                    }
                    show();
                    Thread.sleep(SEARCH_INTERVAL_MILLIS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private void ask(DeviceNetwork network, PeerId peer) {
            Optional<String> name = Optional.empty();
            try {
                name = network.waitingDevices.request(network.connect(peer));
            } catch (RuntimeException e) {
                LOG.debug("Peer {} could not be asked whether it is waiting", peer, e);
            }
            synchronized (this) {
                asked.remove(peer);
                if (name.isPresent())
                    found.put(peer.toBase58(), new WaitingDevice(peer, name.get()));
                else
                    found.remove(peer.toBase58());
            }
            show();
        }

        private void show() {
            List<WaitingDevice> devices;
            synchronized (this) {
                devices = List.copyOf(found.values());
            }
            set(this, new Searching(devices));
        }
    }

    // ------------------------------------------------------------------
    // Transferring the access key
    // ------------------------------------------------------------------

    /** Shows a PIN for the given device, and sends the access key after it was entered. */
    public void add(ProfileId profile, WaitingDevice newDevice) {
        var attempt = new Object();
        begin(attempt, new Connecting(newDevice));
        AppThreads.start("add-device", () -> run(attempt, profile, newDevice));
    }

    private void run(Object attempt, ProfileId profile, WaitingDevice newDevice) {
        try {
            DeviceNetwork network = device.network();
            if (network == null)
                throw new AttemptEndedException(AddDeviceProblem.CONNECTION_LOST);
            try (var opened = network.addDevice.open(network.connect(newDevice.id()))) {
                synchronized (this) {
                    if (activity != attempt)
                        return;
                    channel = opened;
                }
                transfer(attempt, opened, profile, newDevice);
            }
            set(attempt, new Added(newDevice));
        } catch (AttemptEndedException e) {
            LOG.info("The attempt to add a device has ended: {}", e.problem);
            set(attempt, new Failed(newDevice, e.problem));
        } catch (InterruptedException | RuntimeException e) {
            LOG.info("The attempt to add a device was interrupted", e);
            set(attempt, new Failed(newDevice, AddDeviceProblem.CONNECTION_LOST));
        } finally {
            synchronized (this) {
                if (activity == attempt)
                    channel = null;
            }
        }
    }

    private void transfer(Object attempt, AddDeviceChannel opened, ProfileId profile, WaitingDevice newDevice)
            throws AttemptEndedException, InterruptedException {
        try {
            opened.send(AddDeviceMessageProto.newBuilder().setStart(AddDeviceChannel.EMPTY));
            opened.receive(ContentCase.READY, System.nanoTime() + START_TIMEOUT_NANOS);
            String pin = PinExchange.newPin();
            long deadline = System.nanoTime() + pinValidity.toNanos();
            Instant expires = Instant.now().plus(pinValidity);
            for (int entries = 0;; entries++) {
                if (entries == MAX_ENTRIES)
                    throw new AttemptEndedException(AddDeviceProblem.TOO_MANY_ENTRIES);
                set(attempt, new ShowPin(newDevice, pin, expires, entries));
                // from now on, the entry counts
                var round1 = opened.receive(ContentCase.ROUND1, deadline).getRound1();
                ByteString confirmation = verifyPin(opened, pin, round1, deadline);
                if (confirmation != null) {
                    if (!isCurrent(attempt))
                        throw new AttemptEndedException(AddDeviceProblem.CANCELED);
                    send(opened, profile, confirmation);
                    return;
                }
                opened.send(AddDeviceMessageProto.newBuilder().setWrongPin(MAX_ENTRIES - entries - 1));
            }
        } catch (AttemptEndedException e) {
            opened.end(switch (e.problem) {
                case EXPIRED -> AddDeviceEndProto.EXPIRED;
                case TOO_MANY_ENTRIES -> AddDeviceEndProto.TOO_MANY_ENTRIES;
                default -> AddDeviceEndProto.CANCELED;
            });
            throw e;
        }
    }

    /**
     * Returns the confirmation of this device, {@code null} if another PIN was
     * entered.
     */
    private static ByteString verifyPin(AddDeviceChannel opened, String pin, PinRound1Proto round1, long deadline)
            throws AttemptEndedException, InterruptedException {
        PinExchange exchange = opened.newExchange(Role.EXISTING_DEVICE, pin);
        try {
            opened.send(AddDeviceMessageProto.newBuilder().setRound1(exchange.createRound1()));
            var ownRound2 = exchange.createRound2(round1);
            var round2 = opened.receive(ContentCase.ROUND2, deadline).getRound2();
            ByteString ownConfirmation = exchange.createConfirmation(round2);
            opened.send(AddDeviceMessageProto.newBuilder().setRound2(ownRound2));
            var confirmation = opened.receive(ContentCase.CONFIRMATION, deadline).getConfirmation();
            return exchange.isConfirmedBy(confirmation) ? ownConfirmation : null;
        } catch (InvalidExchangeException e) {
            throw new AttemptEndedException(AddDeviceProblem.INVALID);
        }
    }

    /** Must only be called after the PIN has been verified. */
    private void send(AddDeviceChannel opened, ProfileId profile, ByteString confirmation)
            throws AttemptEndedException, InterruptedException {
        opened.send(AddDeviceMessageProto.newBuilder().setAccessKey(AccessKeyTransferProto.newBuilder()
                .setConfirmation(confirmation)
                .setAccessKey(ByteString.copyFrom(device.exportAccessKey(profile)))));
        opened.receive(ContentCase.IMPORTED, System.nanoTime() + START_TIMEOUT_NANOS);
    }
}
