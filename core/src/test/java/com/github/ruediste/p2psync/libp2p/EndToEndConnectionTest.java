package com.github.ruediste.p2psync.libp2p;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.libp2p.core.Host;
import com.github.ruediste.p2psync.libp2p.core.P2PStream;
import com.github.ruediste.p2psync.libp2p.core.multiaddr.Multiaddr;
import com.github.ruediste.p2psync.libp2p.echo.TrivialEchoProtocol;
import com.github.ruediste.p2psync.libp2p.host.HostBuilder;
import com.github.ruediste.p2psync.libp2p.multistream.ProtocolBinding;
import com.github.ruediste.p2psync.libp2p.multistream.ProtocolDescriptor;

/**
 * End-to-end integration test: start two {@link Host} instances on loopback
 * TCP, connect them, and verify the full upgrade pipeline (Noise XX handshake,
 * Yamux negotiation) works.
 *
 * <p>
 * Also exercises an application stream via {@link TrivialEchoProtocol} to prove
 * the per-stream multistream-select + Yamux data path end-to-end.
 */
public class EndToEndConnectionTest {

    private static final long TIMEOUT_SECONDS = 10;

    private CopyOnWriteArrayList<Connection> connectionsOnA;
    private CopyOnWriteArrayList<Connection> connectionsOnB;
    private TrivialEchoProtocol echoProto;
    private Host nodeA;
    private Host nodeB;
    private Connection conn;

    @BeforeEach
    public void setUp() throws Exception {
        connectionsOnA = new CopyOnWriteArrayList<>();
        connectionsOnB = new CopyOnWriteArrayList<>();
        echoProto = new TrivialEchoProtocol();

        nodeA = new HostBuilder()
                .listenAddress("/ip4/127.0.0.1/tcp/0")
                .connectionHandler(connectionsOnA::add)
                .protocolHandler(echoProto)
                .build();

        nodeB = new HostBuilder()
                .listenAddress("/ip4/127.0.0.1/tcp/0")
                .connectionHandler(connectionsOnB::add)
                .build();

        nodeA.start().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        nodeB.start().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        Multiaddr aAddr = nodeA.network().listenAddresses().get(0);
        conn = nodeB.network().connect(nodeA.peerId(), aAddr)
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        // node A can complete the handshake later than node B
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (connectionsOnA.isEmpty() && System.nanoTime() < deadline)
            Thread.sleep(5);
        assertEquals(1, connectionsOnA.size(), "nodeA should have 1 connection");
    }

    @AfterEach
    public void tearDown() throws Exception {
        nodeA.stop().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        nodeB.stop().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    @Test
    public void twoNodesConnectAndExchangeData() throws Exception {
        assertNotNull(conn.secureSession(), "secureSession should be present");
        assertNotNull(conn.muxerSession(), "muxerSession should be present");
        assertEquals(nodeA.peerId(), conn.secureSession().getRemoteId(), "remote peer id should match node A");

        assertEquals(1, connectionsOnA.size(), "nodeA should have 1 connection");
        assertEquals(1, connectionsOnB.size(), "nodeB should have 1 connection");

        assertEquals(nodeB.peerId(), connectionsOnA.get(0).secureSession().getRemoteId());
        assertEquals(nodeA.peerId(), connectionsOnB.get(0).secureSession().getRemoteId());
    }

    @Test
    public void echoProtocolOverYamuxStream() throws Exception {
        TrivialEchoProtocol.Controller echo = nodeB.newStream(List.of(echoProto), conn);

        byte[] sent = "Hello, p2p-sync!".getBytes("UTF-8");
        echo.echo(sent);

        byte[] received = new byte[sent.length];
        int n = echo.read(received, 0, received.length);
        assertEquals(sent.length, n);
        assertArrayEquals(sent, received);

        echo.close();
    }

    @Test
    public void twoNodesMultipleEchoStreams() throws Exception {
        int streamCount = 3;
        TrivialEchoProtocol.Controller[] echoes = new TrivialEchoProtocol.Controller[streamCount];
        for (int i = 0; i < streamCount; i++) {
            echoes[i] = nodeB.newStream(List.of(echoProto), conn);
        }

        for (int i = 0; i < streamCount; i++) {
            byte[] sent = ("stream-" + i + "-data").getBytes("UTF-8");
            echoes[i].echo(sent);

            byte[] received = new byte[sent.length];
            int n = echoes[i].read(received, 0, received.length);
            assertEquals(sent.length, n);
            assertArrayEquals(sent, received, "echo mismatch on stream " + i);

            echoes[i].close();
        }
    }

    /**
     * The channel binding identifies a connection. Verifies that both ends, and
     * the application streams on both sides, see the same value, and that a second
     * connection between the same nodes has a different one.
     */
    @Test
    public void channelBindingIsSharedByBothEndsAndUniquePerConnection() throws Exception {
        var responderBinding = new java.util.concurrent.CompletableFuture<byte[]>();
        var binding = new ProtocolBinding<P2PStream, Void>() {
            @Override
            public ProtocolDescriptor getProtocolDescriptor() {
                return new ProtocolDescriptor("/test/binding");
            }

            @Override
            public P2PStream initInitiator(P2PStream stream, String selectedProtocol) {
                return stream;
            }

            @Override
            public Void initResponder(P2PStream stream, String selectedProtocol) {
                responderBinding.complete(stream.getRemotePeer().orElseThrow().channelBinding());
                return null;
            }
        };
        nodeA.addProtocolHandler(binding);
        byte[] expected = conn.secureSession().getChannelBinding();
        assertEquals(32, expected.length);
        assertArrayEquals(expected, connectionsOnA.get(0).secureSession().getChannelBinding());
        P2PStream stream = nodeB.newStream(List.of(binding), conn);
        assertArrayEquals(expected, stream.getRemotePeer().orElseThrow().channelBinding());
        assertArrayEquals(expected, responderBinding.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));

        nodeB.network().disconnect(conn).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        Connection second = nodeB.network().connect(nodeA.peerId(), nodeA.network().listenAddresses().get(0))
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertFalse(Arrays.equals(expected, second.secureSession().getChannelBinding()));
    }

    /**
     * Closes a connection at one end. Verifies that the other end notices it and
     * establishes a new connection instead of reusing the dead one.
     */
    @Test
    public void connectionClosedByRemoteIsNotReused() throws Exception {
        connectionsOnA.get(0).close();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (!conn.muxerSession().isClosed() && System.nanoTime() < deadline)
            Thread.sleep(5);
        assertTrue(conn.muxerSession().isClosed());

        Connection second = nodeB.network().connect(nodeA.peerId(), nodeA.network().listenAddresses().get(0))
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        assertNotSame(conn, second);
        assertEquals(List.of(second), nodeB.network().connections());
    }
}
