package com.github.ruediste.p2psync.libp2p.discovery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.net.InetAddress;
import java.net.MulticastSocket;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.github.ruediste.p2psync.libp2p.core.Host;
import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.libp2p.core.PeerInfo;
import com.github.ruediste.p2psync.libp2p.core.PeerListener;
import com.github.ruediste.p2psync.libp2p.core.multiaddr.Multiaddr;
import com.github.ruediste.p2psync.libp2p.host.HostBuilder;

/**
 * Loopback mDNS integration tests (mirroring upstream
 * {@code MDnsDiscoveryTest}): discovering one's self and discovering a second
 * peer. These tests rely on real multicast and JmDNS's probe/announce state
 * machine, so they take several seconds each; they run only in the {@code it}
 * profile ({@code mvn test -Pit}), not in the default {@code mvn test} run.
 */
@Tag("integration")
public class MDnsDiscoveryIT {

    private static final String TEST_TAG = "_ipfs-test._udp.local.";
    /** The peers of the other tests are not announced with this one. */
    private static final String RESTART_TAG = "_ipfs-restart-test._udp.local.";
    private static final String SILENT_TAG = "_ipfs-silent-test._udp.local.";
    private static final String LOST = "lost";

    @Test
    public void startAndListenForSelf() throws Exception {
        assumeMulticastAvailable();
        Host host = new HostBuilder().listenAddress("/ip4/127.0.0.1/tcp/0").build();
        host.start().get(10, TimeUnit.SECONDS);
        AtomicReference<PeerInfo> found = new AtomicReference<>();
        MDnsDiscovery d = new MDnsDiscovery(host.peerId(), host.network().listenAddresses(),
                TEST_TAG, Optional.of(InetAddress.getByName("127.0.0.1")));
        try {
            d.start(pi -> {
                if (pi.getPeerId().equals(host.peerId())) {
                    found.set(pi);
                }
            }).get(10, TimeUnit.SECONDS);
            waitFor(() -> found.get() != null, 15_000);
            assertNotNull(found.get(), "expected to discover self");
            assertEquals(host.peerId(), found.get().getPeerId());
            assertFalse(found.get().getAddresses().isEmpty());
        } finally {
            // Do not await graceful mDNS teardown: JmDNS canceling adds several
            // seconds per instance and is irrelevant for the test outcome.
            d.stop();
            host.stop();
        }
    }

    @Test
    public void startAndListenForOther() throws Exception {
        assumeMulticastAvailable();
        Host other = new HostBuilder().listenAddress("/ip4/127.0.0.1/tcp/0").build();
        other.start().get(10, TimeUnit.SECONDS);
        MDnsDiscovery otherD = new MDnsDiscovery(other.peerId(), other.network().listenAddresses(),
                TEST_TAG, Optional.of(InetAddress.getByName("127.0.0.1")));
        otherD.start((peer) -> {
        }).get(10, TimeUnit.SECONDS);

        Host host = new HostBuilder().listenAddress("/ip4/127.0.0.1/tcp/0").build();
        host.start().get(10, TimeUnit.SECONDS);
        AtomicReference<PeerInfo> found = new AtomicReference<>();
        MDnsDiscovery d = new MDnsDiscovery(host.peerId(), host.network().listenAddresses(),
                TEST_TAG, Optional.of(InetAddress.getByName("127.0.0.1")));
        try {
            d.start(pi -> {
                if (pi.getPeerId().equals(other.peerId())) {
                    found.set(pi);
                }
            }).get(10, TimeUnit.SECONDS);
            waitFor(() -> found.get() != null, 15_000);
            assertNotNull(found.get(), "expected to discover the other peer");
            assertEquals(other.peerId(), found.get().getPeerId());
            assertFalse(found.get().getAddresses().isEmpty());
        } finally {
            d.stop();
            host.stop();
            otherD.stop();
            other.stop();
        }
    }

    /**
     * Runs another device in a process which is killed, so it does not say goodbye, and started
     * again on another port. Verifies that the new address is reported each time soon, and that the
     * device is reported as lost only when it is finally stopped cleanly.
     */
    @Test
    public void newPortIsFoundAfterAbruptExit() throws Exception {
        assumeMulticastAvailable();
        PeerId other = PeerId.random();
        var events = new CopyOnWriteArrayList<String>();
        MDnsDiscovery d = new MDnsDiscovery(PeerId.random(), List.of(new Multiaddr("/ip4/127.0.0.1/tcp/5000")),
                RESTART_TAG, Optional.of(InetAddress.getByName("127.0.0.1")));
        try {
            d.start(listener(other, events)).get(10, TimeUnit.SECONDS);
            for (int port : List.of(5001, 5002, 5003)) {
                try (var process = new MDnsPeerProcess(other, port, RESTART_TAG)) {
                    String address = "/ip4/127.0.0.1/tcp/" + port;
                    waitFor(() -> events.contains(address), 15_000);
                    assertEquals(address, events.isEmpty() ? null : events.get(events.size() - 1));
                    if (port == 5003) {
                        process.stop();
                        waitFor(() -> events.contains(LOST), 15_000);
                    }
                }
            }
            assertEquals(List.of("/ip4/127.0.0.1/tcp/5001", "/ip4/127.0.0.1/tcp/5002", "/ip4/127.0.0.1/tcp/5003",
                    LOST), events);
        } finally {
            d.stop();
        }
    }

    /**
     * Verifies another device while it is running, while its process is suspended, and after it was
     * killed. This must report it as lost only if it does not answer, soon, and also report it again
     * when it answers later although it does not announce itself.
     */
    @Test
    public void silentPeerIsLost() throws Exception {
        assumeMulticastAvailable();
        Assumptions.assumeFalse(System.getProperty("os.name").startsWith("Windows"), "Requires signals");
        PeerId other = PeerId.random();
        var events = new CopyOnWriteArrayList<String>();
        MDnsDiscovery d = new MDnsDiscovery(PeerId.random(), List.of(new Multiaddr("/ip4/127.0.0.1/tcp/5000")),
                SILENT_TAG, Optional.of(InetAddress.getByName("127.0.0.1")));
        String address = "/ip4/127.0.0.1/tcp/5001";
        try (var process = new MDnsPeerProcess(other, 5001, SILENT_TAG)) {
            d.start(listener(other, events)).get(10, TimeUnit.SECONDS);
            waitFor(() -> events.contains(address), 15_000);
            d.verify(other).get(10, TimeUnit.SECONDS);
            d.verify(PeerId.random()).get(10, TimeUnit.SECONDS);
            assertEquals(List.of(address), events);

            process.signal("STOP");
            d.verify(other).get(10, TimeUnit.SECONDS);
            assertEquals(List.of(address, LOST), events);
            process.signal("CONT");
            d.queryMissing();
            waitFor(() -> events.size() > 2, 15_000);
            assertEquals(List.of(address, LOST, address), events);

            process.kill();
            d.verify(other).get(10, TimeUnit.SECONDS);
            assertEquals(List.of(address, LOST, address, LOST), events);
        } finally {
            d.stop();
        }
    }

    /** Records the addresses of a peer, and {@link #LOST}. Repetitions are omitted, as they are normal. */
    private static PeerListener listener(PeerId peer, List<String> events) {
        return new PeerListener() {
            @Override
            public void peerFound(PeerInfo info) {
                if (info.getPeerId().equals(peer))
                    add(info.getAddresses().stream().map(Multiaddr::toString).collect(Collectors.joining(",")));
            }

            @Override
            public void peerLost(PeerInfo info) {
                if (info.getPeerId().equals(peer))
                    add(LOST);
            }

            private synchronized void add(String event) {
                if (events.isEmpty() || !events.get(events.size() - 1).equals(event))
                    events.add(event);
            }
        };
    }

    private static void waitFor(BooleanSupplier cond, long timeoutMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) {
                return;
            }
            Thread.sleep(100);
        }
    }

    private static void assumeMulticastAvailable() {
        try (MulticastSocket ms = new MulticastSocket()) {
            InetAddress group = InetAddress.getByName("224.0.0.251");
            ms.joinGroup(new java.net.InetSocketAddress(group, 0), null);
            ms.leaveGroup(new java.net.InetSocketAddress(group, 0), null);
        } catch (Exception e) {
            Assumptions.assumeTrue(false, "mDNS multicast not available in this environment: " + e);
        }
    }
}
