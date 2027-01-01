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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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
        var result = CompletableFuture.supplyAsync(() -> window.runShort(List.of()));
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
        assertNull(window.runShort(List.of(new Period(now.minus(SyncWindowRules.MAX_PER_DAY).minusSeconds(10), now))));
        assertEquals(NetworkAppCtrl.State.STOPPED, network.state());

        var result = CompletableFuture.supplyAsync(() -> window.runShort(List.of()));
        waitFor(window::isOpen);
        assertNull(window.runShort(List.of()));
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
        var result = CompletableFuture.supplyAsync(() -> window.runShort(List.of()));
        waitFor(window::isOpen);
        clock.advance(SyncWindowRules.MAX_DURATION);
        result.get(10, TimeUnit.SECONDS);
        Thread.sleep(50);
        assertEquals(running, device.network());
        network.release("visible");
        waitFor(() -> network.state() == NetworkAppCtrl.State.STOPPED);
    }

    /**
     * This device is importing photos while no other device is available. Verifies that the
     * window stays open until this has been completed, but not longer than the limit.
     */
    @Test
    void windowStaysOpenWhileWorking() throws Exception {
        var working = new AtomicBoolean(true);
        var opened = new AtomicInteger();
        window.setWork(new SyncWindowAppCtrl.BackgroundWork() {
            @Override
            public void windowOpened() {
                opened.incrementAndGet();
            }

            @Override
            public void windowClosed() {
                opened.decrementAndGet();
            }

            @Override
            public boolean isWorking() {
                return working.get();
            }
        });
        for (boolean completes : new boolean[] { true, false }) {
            working.set(true);
            var result = CompletableFuture.supplyAsync(() -> window.runShort(List.of()));
            waitFor(window::isOpen);
            waitFor(() -> opened.get() == 1);
            for (int i = 0; i < 5; i++) {
                clock.advance(SyncWindowRules.IDLE.minusSeconds(1));
                Thread.sleep(20);
            }
            assertFalse(result.isDone());
            if (completes) {
                working.set(false);
                clock.advance(SyncWindowRules.IDLE.plusSeconds(1));
            } else
                clock.advance(SyncWindowRules.MAX_DURATION);
            result.get(10, TimeUnit.SECONDS);
            assertEquals(0, opened.get());
        }
    }

    /** Work which never ends, so only the limit ends the window. */
    private void workAllTheTime(AtomicBoolean working) {
        window.setWork(new SyncWindowAppCtrl.BackgroundWork() {
            @Override
            public void windowOpened() {
                // nothing to do
            }

            @Override
            public void windowClosed() {
                // nothing to do
            }

            @Override
            public boolean isWorking() {
                return working.get();
            }
        });
    }

    private CompletableFuture<SyncWindowAppCtrl.Result> open(AtomicBoolean charging, Period... history)
            throws InterruptedException {
        var result = CompletableFuture.supplyAsync(() -> window.run(List.of(history), charging::get));
        waitFor(window::isOpen);
        return result;
    }

    private void assertStaysOpen(CompletableFuture<?> result) throws InterruptedException {
        Thread.sleep(50); // the window is checked about 10 times
        assertFalse(result.isDone());
    }

    private static Duration duration(CompletableFuture<SyncWindowAppCtrl.Result> result) throws Exception {
        var period = result.get(10, TimeUnit.SECONDS).period();
        return Duration.between(period.start(), period.end());
    }

    /**
     * Charges during the whole window. Verifies that it stays open for 2 hours if there is
     * enough to do, and that it ends if there is nothing to do anymore.
     */
    @Test
    void windowIsLongWhileCharging() throws Exception {
        var working = new AtomicBoolean(true);
        workAllTheTime(working);
        var result = open(new AtomicBoolean(true));
        clock.advance(SyncWindowRules.MAX_DURATION_CHARGING.minusSeconds(1));
        assertStaysOpen(result);
        clock.advance(Duration.ofSeconds(1));
        assertEquals(SyncWindowRules.MAX_DURATION_CHARGING, duration(result));

        result = open(new AtomicBoolean(true));
        clock.advance(Duration.ofMinutes(30));
        assertStaysOpen(result);
        working.set(false);
        clock.advance(SyncWindowRules.IDLE.minusSeconds(1));
        assertStaysOpen(result);
        clock.advance(Duration.ofSeconds(1));
        assertEquals(Duration.ofMinutes(30).plus(SyncWindowRules.IDLE), duration(result));
    }

    /**
     * Plugs in the charger during a window and unplugs it again. Verifies that the window
     * continues after 10 minutes, and ends immediately after unplugging.
     */
    @Test
    void limitChangesWithCharging() throws Exception {
        workAllTheTime(new AtomicBoolean(true));
        var charging = new AtomicBoolean();
        var result = open(charging);
        clock.advance(Duration.ofMinutes(9));
        assertStaysOpen(result);
        charging.set(true);
        clock.advance(Duration.ofMinutes(20));
        assertStaysOpen(result);
        charging.set(false);
        assertEquals(Duration.ofMinutes(29), duration(result));

        // unplugged before the limit: the window continues until then
        charging.set(true);
        result = open(charging);
        clock.advance(Duration.ofMinutes(5));
        charging.set(false);
        assertStaysOpen(result);
        clock.advance(Duration.ofMinutes(5));
        assertEquals(SyncWindowRules.MAX_DURATION, duration(result));
    }

    /**
     * Only one hour of the time per day is left. Verifies that the window ends after this
     * time, although the device is charging.
     */
    @Test
    void timePerDayLimitsLongWindow() throws Exception {
        workAllTheTime(new AtomicBoolean(true));
        var end = Instant.now().minusSeconds(3600);
        var result = open(new AtomicBoolean(true), new Period(end.minus(Duration.ofHours(4)), end));
        clock.advance(Duration.ofMinutes(59));
        assertStaysOpen(result);
        clock.advance(Duration.ofMinutes(1));
        assertEquals(Duration.ofHours(1), duration(result));
    }

    /**
     * A job opens a window, then an alarm a long one. Verifies that the first one ends, that
     * the second one is long and counts the time of the first one, and that neither another
     * alarm nor another job, also if it is stopped, have an effect on it.
     */
    @Test
    void longWindowReplacesWindowOfJob() throws Exception {
        workAllTheTime(new AtomicBoolean(true));
        var job = CompletableFuture.supplyAsync(() -> window.runShort(List.of()));
        waitFor(window::isOpen);
        clock.advance(Duration.ofMinutes(5));
        assertStaysOpen(job);
        var end = Instant.now().minusSeconds(3600);
        var history = new Period(end.minus(Duration.ofHours(4)), end);
        var result = CompletableFuture.supplyAsync(() -> window.run(List.of(history), () -> true));
        assertEquals(Duration.ofMinutes(5), duration(job));
        waitFor(window::isOpen);

        clock.advance(Duration.ofMinutes(30));
        assertStaysOpen(result);
        assertNull(window.run(List.of(), () -> true));
        assertNull(window.runShort(List.of()));
        window.cancelShort();
        assertStaysOpen(result);
        clock.advance(Duration.ofMinutes(25));
        assertEquals(Duration.ofMinutes(55), duration(result));
    }

    /**
     * Verifies that a window started by a job ends after 10 minutes, or when the job is
     * stopped, and that the user can end a long window.
     */
    @Test
    void jobsOpenShortWindows() throws Exception {
        workAllTheTime(new AtomicBoolean(true));
        var job = CompletableFuture.supplyAsync(() -> window.runShort(List.of()));
        waitFor(window::isOpen);
        clock.advance(SyncWindowRules.MAX_DURATION);
        assertEquals(SyncWindowRules.MAX_DURATION, duration(job));

        job = CompletableFuture.supplyAsync(() -> window.runShort(List.of()));
        waitFor(window::isOpen);
        window.cancelShort();
        assertEquals(Duration.ZERO, duration(job));

        var result = open(new AtomicBoolean(true));
        clock.advance(Duration.ofMinutes(30));
        assertStaysOpen(result);
        window.cancel();
        assertEquals(Duration.ofMinutes(30), duration(result));
    }
}
