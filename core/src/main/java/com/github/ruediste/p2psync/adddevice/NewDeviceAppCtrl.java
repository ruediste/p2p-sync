package com.github.ruediste.p2psync.adddevice;

import java.util.Optional;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.adddevice.AddDeviceChannel.Canceled;
import com.github.ruediste.p2psync.adddevice.AddDeviceChannel.PinEntered;
import com.github.ruediste.p2psync.adddevice.PinExchange.InvalidExchangeException;
import com.github.ruediste.p2psync.adddevice.PinExchange.Role;
import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.proto.AddDevice.AddDeviceEndProto;
import com.github.ruediste.p2psync.proto.AddDevice.AddDeviceMessageProto;
import com.github.ruediste.p2psync.proto.AddDevice.AddDeviceMessageProto.ContentCase;
import com.github.ruediste.p2psync.util.Event;

/**
 * The device on which the user wants to use a profile of another device. It can
 * be found while it is waiting. As soon as the other device has contacted this one, the
 * user enters the PIN shown there. See {@code doc/add-device.md}.
 *
 * <p>
 * Only one other device is handled at a time, by the thread of its stream.
 */
public final class NewDeviceAppCtrl {
    private static final Logger LOG = LoggerFactory.getLogger(NewDeviceAppCtrl.class);
    private static final long EXCHANGE_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(30);
    /** The other device ends the attempt earlier. */
    private static final long PIN_TIMEOUT_NANOS = TimeUnit.MINUTES.toNanos(15);

    /** What to show to the user. */
    public sealed interface State {
    }

    /** The device cannot be found. */
    public record Idle() implements State {
    }

    /**
     * The device can be found by the others.
     *
     * @param problem why the last attempt has ended, {@code null} if there was none
     */
    public record Waiting(AddDeviceProblem problem) implements State {
    }

    /** The other device shows the PIN. */
    public record EnterPin(int wrongEntries) implements State {
    }

    /** The PIN is being verified. */
    public record Checking() implements State {
    }

    /** The profile is available, and its data is being downloaded. */
    public record Added(ProfileId profile) implements State {
    }

    /** The device cannot be found anymore. */
    public record Failed(AddDeviceProblem problem) implements State {
    }

    /** Triggered on any thread when {@link #state()} has changed. */
    public final Event<NewDeviceAppCtrl> changed = new Event<>();

    private final Device device;

    // guarded by this
    private State state = new Idle();
    /** To the other device, {@code null} if there is none. */
    private AddDeviceChannel channel;
    /** Since the user has started waiting, for all devices together. */
    private int wrongEntries;

    public NewDeviceAppCtrl(Device device) {
        this.device = device;
        device.closing.addListener(ignored -> stop());
    }

    public synchronized State state() {
        return state;
    }

    /** The name of this device if it can be found. */
    public Optional<String> waitingName() {
        return state() instanceof Waiting ? Optional.of(device.name()) : Optional.empty();
    }

    /** Lets the other devices find this one. */
    public void start() {
        synchronized (this) {
            cancelAttempt();
            wrongEntries = 0;
            state = new Waiting(null);
        }
        changed.trigger(this);
    }

    public void stop() {
        synchronized (this) {
            cancelAttempt();
            state = new Idle();
        }
        changed.trigger(this);
    }

    private void cancelAttempt() {
        if (channel != null)
            channel.add(new Canceled());
        channel = null;
    }

    /**
     * Verifies the PIN in the background.
     *
     * @return false if this is not a complete PIN, or it is not needed at the moment
     */
    public boolean enterPin(String entered) {
        String pin = entered.replaceAll("\\s", "");
        synchronized (this) {
            if (!PinExchange.isValid(pin) || !(state instanceof EnterPin))
                return false;
            state = new Checking();
            channel.add(new PinEntered(pin));
        }
        changed.trigger(this);
        return true;
    }

    /** Only has an effect while the given attempt is running. */
    private boolean set(AddDeviceChannel attempt, State newState) {
        synchronized (this) {
            if (channel != attempt)
                return false;
            state = newState;
            if (!(newState instanceof EnterPin))
                channel = null;
        }
        changed.trigger(this);
        return true;
    }

    /** Called when an existing device has contacted this one. */
    public void attempt(AddDeviceChannel attempt) {
        synchronized (this) {
            if (!(state instanceof Waiting) || channel != null) {
                attempt.end(AddDeviceEndProto.NOT_WAITING);
                return;
            }
            channel = attempt;
        }
        try {
            attempt.receive(ContentCase.START, System.nanoTime() + EXCHANGE_TIMEOUT_NANOS);
            attempt.send(AddDeviceMessageProto.newBuilder().setReady(AddDeviceChannel.EMPTY));
            ProfileId profile;
            do {
                if (!set(attempt, new EnterPin(wrongEntries())))
                    throw new AttemptEndedException(AddDeviceProblem.CANCELED);
                profile = checkPin(attempt, awaitPin(attempt));
            } while (profile == null);
            set(attempt, new Added(profile));
        } catch (AttemptEndedException e) {
            LOG.info("The attempt to add this device has ended: {}", e.problem);
            attempt.end(e.problem == AddDeviceProblem.NOT_IMPORTED ? AddDeviceEndProto.NOT_IMPORTED
                    : AddDeviceEndProto.CANCELED);
            set(attempt, isPermanent(e.problem) ? new Failed(e.problem) : new Waiting(e.problem));
        } catch (InterruptedException | RuntimeException e) {
            LOG.info("The attempt to add this device was interrupted", e);
            set(attempt, new Waiting(AddDeviceProblem.CONNECTION_LOST));
        }
    }

    private boolean isPermanent(AddDeviceProblem problem) {
        return problem == AddDeviceProblem.TOO_MANY_ENTRIES || problem == AddDeviceProblem.NOT_IMPORTED
                || problem == AddDeviceProblem.INVALID || wrongEntries() >= AddDeviceAppCtrl.MAX_ENTRIES;
    }

    private synchronized int wrongEntries() {
        return wrongEntries;
    }

    private String awaitPin(AddDeviceChannel attempt) throws AttemptEndedException, InterruptedException {
        var event = attempt.next(PIN_TIMEOUT_NANOS);
        if (event instanceof PinEntered entered)
            return entered.pin();
        AddDeviceChannel.message(event);
        throw new AttemptEndedException(AddDeviceProblem.INVALID); // no message is expected
    }

    /** Returns the imported profile, {@code null} if the PIN is wrong. */
    private ProfileId checkPin(AddDeviceChannel attempt, String pin)
            throws AttemptEndedException, InterruptedException {
        long deadline = System.nanoTime() + EXCHANGE_TIMEOUT_NANOS;
        synchronized (this) {
            // corrected if the PIN is right, so an aborted exchange counts too
            wrongEntries++;
        }
        PinExchange exchange = attempt.newExchange(Role.NEW_DEVICE, pin);
        try {
            attempt.send(AddDeviceMessageProto.newBuilder().setRound1(exchange.createRound1()));
            var round1 = attempt.receive(ContentCase.ROUND1, deadline).getRound1();
            attempt.send(AddDeviceMessageProto.newBuilder().setRound2(exchange.createRound2(round1)));
            var round2 = attempt.receive(ContentCase.ROUND2, deadline).getRound2();
            attempt.send(AddDeviceMessageProto.newBuilder().setConfirmation(exchange.createConfirmation(round2)));
        } catch (InvalidExchangeException e) {
            throw new AttemptEndedException(AddDeviceProblem.INVALID);
        }
        var answer = AddDeviceChannel.message(attempt.next(deadline - System.nanoTime()));
        if (answer.getContentCase() == ContentCase.WRONGPIN) {
            if (wrongEntries() >= AddDeviceAppCtrl.MAX_ENTRIES)
                throw new AttemptEndedException(AddDeviceProblem.TOO_MANY_ENTRIES);
            return null;
        }
        // Without this check, the user could be given the profile of an attacker
        if (answer.getContentCase() != ContentCase.ACCESSKEY
                || !exchange.isConfirmedBy(answer.getAccessKey().getConfirmation()))
            throw new AttemptEndedException(AddDeviceProblem.INVALID);
        synchronized (this) {
            if (channel != attempt)
                throw new AttemptEndedException(AddDeviceProblem.CANCELED);
        }
        ProfileId profile;
        try {
            profile = device.importAccessKey(answer.getAccessKey().getAccessKey().toByteArray());
        } catch (IllegalArgumentException e) {
            throw new AttemptEndedException(AddDeviceProblem.NOT_IMPORTED);
        }
        try {
            attempt.send(AddDeviceMessageProto.newBuilder().setImported(AddDeviceChannel.EMPTY));
        } catch (RuntimeException e) {
            LOG.debug("The existing device has not been told about the import", e);
        }
        return profile;
    }
}
