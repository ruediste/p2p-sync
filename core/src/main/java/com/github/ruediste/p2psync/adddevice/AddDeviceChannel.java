package com.github.ruediste.p2psync.adddevice;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import com.github.ruediste.p2psync.adddevice.PinExchange.Role;
import com.github.ruediste.p2psync.device.MessageFraming;
import com.github.ruediste.p2psync.libp2p.core.P2PStream;
import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.libp2p.core.RemotePeer;
import com.github.ruediste.p2psync.proto.AddDevice.AddDeviceEmptyProto;
import com.github.ruediste.p2psync.proto.AddDevice.AddDeviceEndProto;
import com.github.ruediste.p2psync.proto.AddDevice.AddDeviceMessageProto;
import com.github.ruediste.p2psync.proto.AddDevice.AddDeviceMessageProto.ContentCase;
import com.github.ruediste.p2psync.util.AppThreads;

/**
 * The stream between the new and the existing device. What the user does is put into the
 * same queue as the messages received, so a single thread can wait for both.
 */
public final class AddDeviceChannel implements AutoCloseable {
    static final AddDeviceEmptyProto EMPTY = AddDeviceEmptyProto.getDefaultInstance();
    /** Limits what the other device can cause. */
    private static final int MAX_QUEUED = 20;

    sealed interface Event {
    }

    record Received(AddDeviceMessageProto message) implements Event {
    }

    record PinEntered(String pin) implements Event {
    }

    /** By the user of this device. */
    record Canceled() implements Event {
    }

    record Disconnected() implements Event {
    }

    private final P2PStream stream;
    private final PeerId self;
    private final RemotePeer remote;
    private final BlockingQueue<Event> events = new LinkedBlockingQueue<>();

    AddDeviceChannel(P2PStream stream, PeerId self) {
        this.stream = stream;
        this.self = self;
        remote = stream.getRemotePeer()
                .orElseThrow(() -> new IllegalStateException("The connection is not secured"));
        AppThreads.start("add-device-reader", this::read);
    }

    private void read() {
        try {
            while (events.size() < MAX_QUEUED)
                events.add(new Received(MessageFraming.read(stream.getIn(), AddDeviceMessageProto.parser())));
            stream.close();
        } catch (RuntimeException e) {
            // closed by one of the devices, or malformed
        }
        events.add(new Disconnected());
    }

    PinExchange newExchange(Role role, String pin) {
        return new PinExchange(role, pin, remote.channelBinding(), self, remote.id());
    }

    void add(Event event) {
        events.add(event);
    }

    /** Waits for the next event. Returns {@code null} after the timeout. */
    Event next(long timeoutNanos) throws InterruptedException {
        return events.poll(Math.max(0, timeoutNanos), TimeUnit.NANOSECONDS);
    }

    /**
     * Waits for the next message, which must have the given content.
     *
     * @param deadline in terms of {@link System#nanoTime()}
     */
    AddDeviceMessageProto receive(ContentCase expected, long deadline)
            throws AttemptEndedException, InterruptedException {
        while (true) {
            Event event = next(deadline - System.nanoTime());
            if (event instanceof PinEntered)
                continue; // too early
            var message = message(event);
            if (message.getContentCase() != expected)
                throw new AttemptEndedException(AddDeviceProblem.INVALID);
            return message;
        }
    }

    /**
     * Returns the message received.
     *
     * @param event {@code null} if there was none within the time allowed
     * @throws AttemptEndedException if the attempt has ended for any reason
     */
    static AddDeviceMessageProto message(Event event) throws AttemptEndedException {
        if (event == null)
            throw new AttemptEndedException(AddDeviceProblem.EXPIRED);
        if (event instanceof Canceled)
            throw new AttemptEndedException(AddDeviceProblem.CANCELED);
        if (event instanceof Received received) {
            if (received.message.hasEnded())
                throw new AttemptEndedException(AddDeviceProblem.of(received.message.getEnded()));
            return received.message;
        }
        throw new AttemptEndedException(AddDeviceProblem.CONNECTION_LOST);
    }

    void send(AddDeviceMessageProto.Builder message) {
        MessageFraming.write(stream.getOut(), message.build());
    }

    /** Tells the other device why nothing follows, if it is still there. */
    void end(AddDeviceEndProto reason) {
        try {
            send(AddDeviceMessageProto.newBuilder().setEnded(reason));
        } catch (RuntimeException e) {
            // it notices the closed stream as well
        }
    }

    @Override
    public void close() {
        stream.close();
    }
}
