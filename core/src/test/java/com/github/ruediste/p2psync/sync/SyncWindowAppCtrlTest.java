package com.github.ruediste.p2psync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.NetworkAppCtrl;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.device.TestDevices;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.sync.SyncWindowRules.Period;

/**
 * Tests the sync windows with a real network on the loopback interface and a
 * simulated clock, which only advances when the test wants it.
 */
class SyncWindowAppCtrlTest {
    /** The controller waits until the test advances the time. */
    private static final class TestClock implements SyncWindowAppCtrl.Clock {
        private long now;

        @Override
        public synchronized long nanoTime() {
            return now;
        }

        @Override
        public void await(Object lock, long nanos) throws InterruptedException {
            lock.wait(5);
        }

        synchronized void advance(Duration duration) {
            now += duration.toNanos();
        }
    }

    @TempDir
    Path tempDir;
    private final TestClock clock = new TestClock();
    private final Device device = new Device();
    private final Device other = new Device();
    private NetworkAppCtrl network;
    private SyncWindowAppCtrl window;
    private ProfileId alice;

    @BeforeEach
    void setUp() {
        device.start(tempDir.resolve("a.db").toString(), "Phone");
        other.start(tempDir.resolve("b.db").toString());
        alice = device.createProfile("Alice");
        TestDevices.importAndJoin(other, device.exportAccessKey(alice), device);
        network = new NetworkAppCtrl(device, NetworkConfig::loopback, Duration.ZERO);
        window = new SyncWindowAppCtrl(device, network, clock);
    }

    @AfterEach
    void tearDown() {
        device.close();
        other.close();
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < end, "Timeout");
            Thread.sleep(5);
        }
    }

    /**
     * Changes the data of the other device while the phone is disconnected. Verifies
     * that it arrives during a window, that the window ends after the minimum
     * duration, and that the network is stopped afterwards.
     */
    @Test
    void changesArriveDuringWindow() throws Exception {
        other.modify(() -> other.profileSyncUnit(alice).contacts
                .create(ContactProto.newBuilder().setFirstName("Bob").build()));
        other.startNetwork(NetworkConfig.loopback());
        var result = CompletableFuture.supplyAsync(() -> window.run(List.of()));
        waitFor(() -> device.network() != null);
        assertTrue(window.isOpen());
        device.network().peerFound(other.network().self());
        waitFor(() -> device.read(() -> device.profileSyncUnit(alice).contacts.list().size()) == 1);
        waitFor(() -> !device.network().isTransferring());

        clock.advance(SyncWindowRules.MIN_DURATION.minusSeconds(1));
        Thread.sleep(50);
        assertFalse(result.isDone());
        clock.advance(SyncWindowRules.IDLE.plusSeconds(1));
        var completed = result.get(10, TimeUnit.SECONDS);
        assertEquals(1, completed.peers());
        assertNull(completed.problem());
        assertFalse(window.isOpen());
        waitFor(() -> device.network() == null);
    }

    /**
     * Verifies that no window is opened if the time of the day has been used up,
     * and
     * that an open window can be cancelled.
     */
    @Test
    void windowIsLimitedAndCancelled() throws Exception {
        var now = Instant.now();
        assertNull(window.run(List.of(new Period(now.minus(SyncWindowRules.MAX_PER_DAY).minusSeconds(10), now))));
        assertEquals(NetworkAppCtrl.State.STOPPED, network.state());

        var result = CompletableFuture.supplyAsync(() -> window.run(List.of()));
        waitFor(window::isOpen);
        assertNull(window.run(List.of()));
        window.cancel();
        assertEquals(0, result.get(10, TimeUnit.SECONDS).peers());
    }

    /**
     * The network is used by the visible application during a window. Verifies that
     * the end of the window does not stop it.
     */
    @Test
    void windowDoesNotStopNetworkOfOthers() throws Exception {
        network.request("visible");
        waitFor(() -> network.state() == NetworkAppCtrl.State.RUNNING);
        var running = device.network();
        var result = CompletableFuture.supplyAsync(() -> window.run(List.of()));
        waitFor(window::isOpen);
        clock.advance(SyncWindowRules.MAX_DURATION);
        result.get(10, TimeUnit.SECONDS);
        Thread.sleep(50);
        assertEquals(running, device.network());
        network.release("visible");
        waitFor(() -> network.state() == NetworkAppCtrl.State.STOPPED);
    }
}
