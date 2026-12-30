package com.github.ruediste.p2psync.libp2p.transport.tcp;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import com.github.ruediste.p2psync.libp2p.core.ConnectionEstablishedListener;
import com.github.ruediste.p2psync.libp2p.core.RawConnection;
import com.github.ruediste.p2psync.libp2p.core.multiaddr.Multiaddr;
import com.github.ruediste.p2psync.libp2p.transport.ListeningTransport;
import com.github.ruediste.p2psync.util.AppThreads;

/**
 * Wraps a bound {@link ServerSocket}. {@link #start()} spawns one dedicated
 * thread running an accept loop. Each accepted socket gets its own
 * fresh thread that runs the full connection upgrade sequence
 * synchronously before invoking the application's
 * {@link ConnectionEstablishedListener}.
 *
 * <p>
 * Accepted sockets are tracked until they are closed by the layers above (or by
 * this server), so {@link #close()} can also abort connections that are still
 * stuck in the Noise handshake.
 */
public final class TcpServer implements ListeningTransport {

    /**
     * Upper bound of the open connections accepted, including those which have not
     * been authenticated yet. Further ones are closed immediately.
     */
    static final int MAX_CONNECTIONS = AppThreads.limit(1024, 32);

    private final ServerSocket serverSocket;
    private final Consumer<RawConnection> connectionHandler;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<Socket, RawConnection> connections = new LinkedHashMap<>();
    private Thread acceptThread;

    public TcpServer(ServerSocket serverSocket, Consumer<RawConnection> connectionHandler) {
        this.serverSocket = serverSocket;
        this.connectionHandler = connectionHandler;
    }

    @Override
    public Multiaddr getActualListeningAddr() {
        return SocketUtils.toMultiaddr(serverSocket.getInetAddress(), serverSocket.getLocalPort());
    }

    public void start() {
        lock.lock();
        try {
            if (acceptThread != null) {
                throw new IllegalStateException("Server already started");
            }
            acceptThread = AppThreads.unstarted("tcp-accept-" + serverSocket.getLocalPort(), this::acceptLoop);
            acceptThread.start();
        } finally {
            lock.unlock();
        }
    }

    private void acceptLoop() {
        try {
            while (!closed.get()) {
                Socket socket;
                try {
                    socket = serverSocket.accept();
                } catch (IOException e) {
                    if (closed.get()) {
                        break;
                    }
                    throw new UncheckedIOException(e);
                }
                RawConnection connection = register(socket);
                if (connection != null)
                    AppThreads.start("tcp-handle-" + socket.getRemoteSocketAddress(),
                            () -> handleAccepted(socket, connection));
            }
        } catch (RuntimeException e) {
            if (!closed.get()) {
                throw e;
            }
        }
    }

    /** Returns {@code null} if there are too many connections. */
    private RawConnection register(Socket socket) {
        lock.lock();
        try {
            if (!closed.get() && connections.size() < MAX_CONNECTIONS) {
                RawConnection connection = SocketUtils.toConnection(socket, false,
                        () -> removeConnection(socket));
                connections.put(socket, connection);
                return connection;
            }
        } finally {
            lock.unlock();
        }
        try {
            socket.close();
        } catch (IOException ignored) {
            // nobody uses it
        }
        return null;
    }

    private void handleAccepted(Socket socket, RawConnection connection) {
        try {
            connectionHandler.accept(connection);
        } catch (RuntimeException e) {
            // The handler failed to upgrade/take over the connection; nothing
            // owns the socket anymore, so close it. On success the socket
            // stays open: its lifecycle is now owned by the layers above
            // (they close it via Connection.close()).
            removeConnection(socket);
            try {
                socket.close();
            } catch (IOException ignored) {
                // ignore close failure
            }
            throw e;
        }
    }

    private void removeConnection(Socket socket) {
        lock.lock();
        try {
            connections.remove(socket);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        List<Socket> toClose;
        Thread thread;
        lock.lock();
        try {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            try {
                serverSocket.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            toClose = new ArrayList<>(connections.keySet());
            connections.clear();
            thread = acceptThread;
            acceptThread = null;
        } finally {
            lock.unlock();
        }
        for (Socket socket : toClose) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // best-effort shutdown
            }
        }
        if (thread != null) {
            try {
                thread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public List<RawConnection> getConnections() {
        lock.lock();
        try {
            return Collections.unmodifiableList(new ArrayList<>(connections.values()));
        } finally {
            lock.unlock();
        }
    }
}
