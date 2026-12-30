package com.github.ruediste.p2psync.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ConnectException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.libp2p.core.multiaddr.Protocol;

/** Tests starting and stopping the network on demand. */
class NetworkAppCtrlTest {
    @TempDir
    Path tempDir;
    private final Device device = new Device();
    private final AtomicReference<NetworkConfig> config = new AtomicReference<>(NetworkConfig.loopback());

    @BeforeEach
    void setUp() {
        device.start(tempDir.resolve("device.db").toString());
        device.createProfile("Alice");
    }

    @AfterEach
    void tearDown() {
        device.close();
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < end, "Timeout");
            Thread.sleep(5);
        }
    }

    private NetworkAppCtrl controller(Duration linger) {
        return new NetworkAppCtrl(device, config::get, linger);
    }

    /**
     * Uses two requests. Verifies that the network runs until both have been
     * released, and that a request within the lingering time keeps the same
     * network.
     */
    @Test
    void networkRunsWhileRequested() throws Exception {
        var ctrl = controller(Duration.ofMillis(300));
        ctrl.request("a");
        ctrl.request("b");
        waitFor(() -> ctrl.state() == NetworkAppCtrl.State.RUNNING);
        var network = device.network();
        ctrl.release("a");
        ctrl.release("b");
        ctrl.request("c");
        Thread.sleep(500);
        assertEquals(network, device.network());
        ctrl.release("c");
        waitFor(() -> ctrl.state() == NetworkAppCtrl.State.STOPPED);
        assertNull(device.network());
    }

    /**
     * Lets starting fail. Verifies that the reason is available, and that the next
     * restart succeeds. Another restart replaces the network.
     */
    @Test
    void failureIsReportedAndRestartRecovers() throws Exception {
        config.set(new NetworkConfig("/ip4/192.0.2.1/tcp/0", false, null, Duration.ofMinutes(1)));
        var ctrl = controller(Duration.ZERO);
        ctrl.request("a");
        waitFor(() -> ctrl.state() == NetworkAppCtrl.State.FAILED);
        assertNotNull(ctrl.problem());
        config.set(NetworkConfig.loopback());
        ctrl.restart();
        waitFor(() -> ctrl.state() == NetworkAppCtrl.State.RUNNING);
        assertNull(ctrl.problem());
        var network = device.network();
        ctrl.restart();
        waitFor(() -> device.network() != null && device.network() != network);
        assertNotEquals(network, device.network());
    }

    /**
     * A phone starts and stops the network many times without restarting the
     * application. Verifies that no platform thread remains, and that the port is
     * closed.
     */
    @Test
    void nothingRemainsAfterStopping() throws Exception {
        var before = threads();
        int port = 0;
        for (int i = 0; i < 20; i++) {
            device.startNetwork(NetworkConfig.loopback());
            port = device.network().self().getAddresses().get(0).getFirstComponent(Protocol.TCP).getIntValue();
            device.stopNetwork();
        }
        int last = port;
        Assertions.assertThrows(ConnectException.class,
                () -> new Socket(InetAddress.getLoopbackAddress(), last).close());
        waitFor(() -> before.containsAll(threads()));
    }

    /** Those of the application, without the ones managed by the JVM. */
    private static Set<String> threads() {
        return Thread.getAllStackTraces().keySet().stream().map(thread -> thread.getName() + "#" + thread.threadId())
                .filter(name -> !name.startsWith("ForkJoinPool") && !name.startsWith("VirtualThread")
                        && !name.startsWith("Attach") && !name.contains("Cleaner"))
                .collect(Collectors.toSet());
    }
}
