package com.github.ruediste.p2psync.adddevice;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.adddevice.NewDeviceAppCtrl.EnterPin;
import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.proto.AddDevice.AddDeviceMessageProto;
import com.github.ruediste.p2psync.proto.AddDevice.AddDeviceMessageProto.ContentCase;

/** Adds a device using two devices connected by the loopback interface. */
class AddDeviceTest {
    @TempDir
    Path tempDir;

    private final Device existing = new Device();
    private final Device added = new Device();
    private ProfileId alice;

    @BeforeEach
    void setUp() {
        existing.start(tempDir.resolve("existing.db").toString(), "Phone");
        alice = existing.createProfile("Alice");
        added.start(tempDir.resolve("added.db").toString(), "Computer at home");
        existing.startNetwork(NetworkConfig.loopback());
        added.startNetwork(NetworkConfig.loopback());
        existing.network().peerFound(added.network().self());
    }

    @AfterEach
    void tearDown() {
        existing.close();
        added.close();
    }

    private void waitFor(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline,
                    () -> "Timeout: " + existing.addDevice.state() + ", " + added.newDevice.state());
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** Lets the existing device find the new one. */
    private WaitingDevice find(AddDeviceAppCtrl ctrl) {
        added.newDevice.start();
        ctrl.startSearching();
        waitFor(() -> ctrl.state() instanceof AddDeviceAppCtrl.Searching searching
                && !searching.devices().isEmpty());
        return ((AddDeviceAppCtrl.Searching) ctrl.state()).devices().getFirst();
    }

    /** Lets the existing device show a PIN. */
    private String showPin(AddDeviceAppCtrl ctrl) {
        ctrl.add(alice, find(ctrl));
        waitFor(() -> ctrl.state() instanceof AddDeviceAppCtrl.ShowPin);
        waitFor(() -> added.newDevice.state() instanceof EnterPin);
        return ((AddDeviceAppCtrl.ShowPin) ctrl.state()).pin();
    }

    private static String wrong(String pin) {
        return pin.substring(0, 5) + (pin.charAt(5) == '0' ? '1' : '0');
    }

    /**
     * Enters the PIN shown on the other device, with a space as it is displayed.
     * Verifies that the device is found by its name, that both devices tell that it
     * worked, and that the new one has the same access key.
     */
    @Test
    void deviceIsAdded() {
        String pin = showPin(existing.addDevice);
        assertFalse(added.newDevice.enterPin("12345"));
        assertTrue(added.profileConfigurations().isEmpty());
        assertTrue(added.newDevice.enterPin(pin.substring(0, 3) + " " + pin.substring(3)));
        waitFor(() -> existing.addDevice.state() instanceof AddDeviceAppCtrl.Added);
        assertEquals("Computer at home", ((AddDeviceAppCtrl.Added) existing.addDevice.state()).device().name());
        waitFor(() -> added.newDevice.state().equals(new NewDeviceAppCtrl.Added(alice)));
        assertArrayEquals(existing.exportAccessKey(alice), added.exportAccessKey(alice));
        assertTrue(added.newDevice.waitingName().isEmpty());
    }

    /**
     * Enters wrong PINs. Verifies that the right one is still accepted after two of
     * them, that the third one ends the attempt on both devices, and that nothing is
     * transferred in this case.
     */
    @Test
    void wrongPinIsRejected() {
        String pin = showPin(existing.addDevice);
        for (int i = 1; i <= 3; i++) {
            assertTrue(added.newDevice.enterPin(wrong(pin)));
            int entries = i;
            if (i < 3)
                waitFor(() -> added.newDevice.state().equals(new EnterPin(entries)));
        }
        waitFor(() -> existing.addDevice.state() instanceof AddDeviceAppCtrl.Failed);
        assertEquals(AddDeviceProblem.TOO_MANY_ENTRIES,
                ((AddDeviceAppCtrl.Failed) existing.addDevice.state()).problem());
        waitFor(() -> added.newDevice.state()
                .equals(new NewDeviceAppCtrl.Failed(AddDeviceProblem.TOO_MANY_ENTRIES)));
        assertFalse(added.newDevice.enterPin(pin));
        assertTrue(added.profileConfigurations().isEmpty());

        pin = showPin(existing.addDevice);
        for (int i = 1; i <= 2; i++) {
            added.newDevice.enterPin(wrong(pin));
            int entries = i;
            waitFor(() -> added.newDevice.state().equals(new EnterPin(entries)));
        }
        added.newDevice.enterPin(pin);
        waitFor(() -> added.newDevice.state().equals(new NewDeviceAppCtrl.Added(alice)));
    }

    /**
     * Waits until the PIN has expired. Verifies that both devices tell so, that the PIN
     * cannot be entered anymore, and that the new device can be found again.
     */
    @Test
    void pinExpires() {
        var ctrl = new AddDeviceAppCtrl(existing, Duration.ofMillis(300));
        String pin = showPin(ctrl);
        waitFor(() -> ctrl.state() instanceof AddDeviceAppCtrl.Failed);
        assertEquals(AddDeviceProblem.EXPIRED, ((AddDeviceAppCtrl.Failed) ctrl.state()).problem());
        waitFor(() -> added.newDevice.state().equals(new NewDeviceAppCtrl.Waiting(AddDeviceProblem.EXPIRED)));
        assertFalse(added.newDevice.enterPin(pin));
        assertTrue(added.profileConfigurations().isEmpty());
        assertEquals("Computer at home", added.newDevice.waitingName().orElseThrow());
    }

    /**
     * Cancels on each of the devices while the PIN is shown. Verifies that the other
     * one is told.
     */
    @Test
    void attemptIsCanceled() {
        showPin(existing.addDevice);
        existing.addDevice.stop();
        waitFor(() -> added.newDevice.state().equals(new NewDeviceAppCtrl.Waiting(AddDeviceProblem.CANCELED)));
        assertEquals(new AddDeviceAppCtrl.Idle(), existing.addDevice.state());

        showPin(existing.addDevice);
        added.newDevice.stop();
        waitFor(() -> existing.addDevice.state() instanceof AddDeviceAppCtrl.Failed);
        assertEquals(new NewDeviceAppCtrl.Idle(), added.newDevice.state());
    }

    /**
     * Asks a device which is not waiting, and tries to add it nevertheless. Verifies that
     * it does not tell its name, and rejects the attempt.
     */
    @Test
    void deviceMustBeWaiting() {
        var connection = existing.network().connect(added.network().self().getPeerId());
        assertTrue(existing.network().waitingDevices.request(connection).isEmpty());
        existing.addDevice.add(alice, new WaitingDevice(added.network().self().getPeerId(), "Computer"));
        waitFor(() -> existing.addDevice.state() instanceof AddDeviceAppCtrl.Failed);
        assertEquals(AddDeviceProblem.NOT_WAITING,
                ((AddDeviceAppCtrl.Failed) existing.addDevice.state()).problem());
        assertEquals(new NewDeviceAppCtrl.Idle(), added.newDevice.state());
    }

    /**
     * An attacker offers an access key without knowing the PIN, by sending an arbitrary
     * confirmation. Verifies that the new device does not import it, and does not wait
     * any longer.
     */
    @Test
    void accessKeyOfAttackerIsRejected() throws Exception {
        added.newDevice.start();
        var connection = existing.network().connect(added.network().self().getPeerId());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try (var channel = existing.network().addDevice.open(connection)) {
            channel.send(AddDeviceMessageProto.newBuilder().setStart(AddDeviceChannel.EMPTY));
            channel.receive(ContentCase.READY, deadline);
            waitFor(() -> added.newDevice.state() instanceof EnterPin);
            added.newDevice.enterPin("123456");
            var exchange = channel.newExchange(PinExchange.Role.EXISTING_DEVICE, "654321");
            var round1 = channel.receive(ContentCase.ROUND1, deadline).getRound1();
            channel.send(AddDeviceMessageProto.newBuilder().setRound1(exchange.createRound1()));
            var ownRound2 = exchange.createRound2(round1);
            var round2 = channel.receive(ContentCase.ROUND2, deadline).getRound2();
            var confirmation = exchange.createConfirmation(round2);
            channel.send(AddDeviceMessageProto.newBuilder().setRound2(ownRound2));
            assertFalse(exchange.isConfirmedBy(channel.receive(ContentCase.CONFIRMATION, deadline)
                    .getConfirmation()));
            var message = AddDeviceMessageProto.newBuilder();
            message.getAccessKeyBuilder().setConfirmation(confirmation)
                    .setAccessKey(com.google.protobuf.ByteString.copyFrom(existing.exportAccessKey(alice)));
            channel.send(message);
            waitFor(() -> added.newDevice.state()
                    .equals(new NewDeviceAppCtrl.Failed(AddDeviceProblem.INVALID)));
        }
        assertEquals(List.of(), added.profileConfigurations());
        assertInstanceOf(NewDeviceAppCtrl.Failed.class, added.newDevice.state());
    }

    /**
     * Adds a device which has the profile already. Verifies that both devices tell
     * that it could not be saved.
     */
    @Test
    void existingProfileIsReported() {
        added.importAccessKey(existing.exportAccessKey(alice));
        added.newDevice.enterPin("000000");
        String pin = showPin(existing.addDevice);
        added.newDevice.enterPin(pin);
        waitFor(() -> added.newDevice.state().equals(new NewDeviceAppCtrl.Failed(AddDeviceProblem.NOT_IMPORTED)));
        waitFor(() -> existing.addDevice.state() instanceof AddDeviceAppCtrl.Failed failed
                && failed.problem() == AddDeviceProblem.NOT_IMPORTED);
    }
}
