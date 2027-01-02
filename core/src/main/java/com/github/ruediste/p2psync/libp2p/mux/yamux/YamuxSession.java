package com.github.ruediste.p2psync.libp2p.mux.yamux;

import java.io.EOFException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.libp2p.core.P2PInputStream;
import com.github.ruediste.p2psync.libp2p.core.P2POutputStream;
import com.github.ruediste.p2psync.libp2p.core.P2PStream;
import com.github.ruediste.p2psync.libp2p.core.RemotePeer;
import com.github.ruediste.p2psync.libp2p.multistream.Multistream;
import com.github.ruediste.p2psync.libp2p.multistream.ProtocolBinding;
import com.github.ruediste.p2psync.libp2p.mux.MuxerSession;
import com.github.ruediste.p2psync.util.AppThreads;

/**
 * A single Yamux multiplexed session over one underlying connection
 * (Noise-encrypted {@link P2PStream}). Owns the reader thread and the
 * writer lock, and manages all {@link YamuxStream}s.
 */
public final class YamuxSession implements MuxerSession {

    private static final Logger LOG = LoggerFactory.getLogger(YamuxSession.class);

    static final int INITIAL_WINDOW_SIZE = 256 * 1024;

    /**
     * Upper bound on concurrently accepted inbound streams. Beyond this the
     * session refuses new SYNs with RST instead of spawning unbounded worker
     * threads.
     */
    static final int MAX_INBOUND_STREAMS = AppThreads.limit(256, 32);

    private final P2PInputStream in;
    private final P2POutputStream out;
    private final boolean initiator;

    final int initialWindowSize = INITIAL_WINDOW_SIZE;

    private final YamuxStreamIdGenerator idGenerator;
    final ConcurrentHashMap<Long, YamuxStream> streams = new ConcurrentHashMap<>();
    private final Object streamMonitor = new Object();
    private final Semaphore inboundStreamSlots = new Semaphore(MAX_INBOUND_STREAMS);

    /** Highest remote SYN stream id seen, read only by the session reader. */
    private long lastRemoteSynId;

    final ReentrantLock writerLock = new ReentrantLock();
    private volatile boolean closed;
    /** The number of frames received so far. Guarded by {@link #receiveMonitor}. */
    private long receivedFrames;
    private final Object receiveMonitor = new Object();

    private final Multistream<?, ?> appMultistream;
    private final Optional<RemotePeer> remotePeer;

    public YamuxSession(P2PInputStream in, P2POutputStream out, boolean initiator,
            Multistream<?, ?> appMultistream, Optional<RemotePeer> remotePeer) {
        this.in = in;
        this.out = out;
        this.initiator = initiator;
        this.idGenerator = new YamuxStreamIdGenerator(initiator);
        this.appMultistream = appMultistream;
        this.remotePeer = remotePeer;

        AppThreads.start("yamux-reader", this::readerLoop);
    }

    /**
     * The authenticated remote peer, empty if the underlying stream is not secured.
     */
    public Optional<RemotePeer> getRemotePeer() {
        return remotePeer;
    }

    public boolean isInitiator() {
        return initiator;
    }

    @Override
    public boolean isClosed() {
        return closed;
    }

    @Override
    public boolean hasStreams() {
        return !streams.isEmpty();
    }

    // ---- reader loop ----

    private void readerLoop() {
        try {
            while (!closed) {
                YamuxFrame frame;
                try {
                    frame = YamuxFrameIO.readFrame(in);
                } catch (UncheckedIOException e) {
                    if (e.getCause() instanceof EOFException || closed) {
                        break;
                    }
                    throw e;
                }
                synchronized (receiveMonitor) {
                    receivedFrames++;
                    receiveMonitor.notifyAll();
                }
                if (closed)
                    break;

                dispatchFrame(frame);
            }
        } catch (RuntimeException e) {
            if (!closed) {
                LOG.warn("Yamux reader error", e);
            }
        } finally {
            // Without a reader the session is dead: mark it as closed, so it is
            // not reused for new streams, and release the connection.
            close();
        }
    }

    private void dispatchFrame(YamuxFrame frame) {
        switch (frame.type) {
            case DATA -> handleDataOrControl(frame);
            case WINDOW_UPDATE -> handleWindowUpdate(frame);
            case PING -> handlePing(frame);
            case GO_AWAY -> handleGoAway(frame);
        }
    }

    private void handleDataOrControl(YamuxFrame frame) {
        if (frame.flags.contains(YamuxFlag.RST)) {
            handleRst(frame);
            return;
        }
        if (frame.flags.contains(YamuxFlag.SYN)) {
            handleSyn(frame);
        }
        if (frame.flags.contains(YamuxFlag.FIN)) {
            handleFin(frame);
        }

        if (frame.type == YamuxType.DATA && frame.data != null && frame.data.length > 0) {
            YamuxStream stream = streams.get(frame.streamId);
            if (stream != null && !stream.receiveData(frame.data)) {
                LOG.warn("Yamux stream {} exceeded its receive window; resetting",
                        frame.streamId);
                doReset(stream);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void handleSyn(YamuxFrame frame) {
        if (!YamuxStreamIdGenerator.isRemoteSynStreamIdValid(!initiator, frame.streamId)) {
            throw new RuntimeException("Invalid remote SYN stream ID: " + frame.streamId);
        }
        if (frame.streamId <= lastRemoteSynId) {
            throw new RuntimeException("Non-monotonic remote SYN stream ID: " + frame.streamId
                    + " (last was " + lastRemoteSynId + ")");
        }
        lastRemoteSynId = frame.streamId;
        if (streams.containsKey(frame.streamId)) {
            throw new RuntimeException("Duplicate remote SYN stream ID: " + frame.streamId);
        }
        if (!inboundStreamSlots.tryAcquire()) {
            // Refuse new streams instead of spawning unbounded handlers.
            writeFrameLocked(new YamuxFrame(frame.streamId, YamuxType.DATA, YamuxFlag.RST.asSet(), 0));
            return;
        }

        YamuxStream stream;
        try {
            stream = new YamuxStream(frame.streamId, this, false);
            streams.put(frame.streamId, stream);
            notifyStreamsChanged();

            writeFrameLocked(new YamuxFrame(frame.streamId, YamuxType.WINDOW_UPDATE,
                    YamuxFlag.ACK.asSet(), 0));
        } catch (RuntimeException e) {
            inboundStreamSlots.release();
            throw e;
        }

        if (appMultistream == null) {
            inboundStreamSlots.release();
            return;
        }

        AppThreads.start("yamux-stream-" + frame.streamId, () -> {
            try {
                P2PStream p2pStream = stream.asP2PStream(false);
                ((Multistream<Object, Object>) appMultistream).negotiateResponder(p2pStream);
            } catch (RuntimeException e) {
                if (!closed) {
                    LOG.debug("Yamux stream {} handler failed", frame.streamId, e);
                    stream.resetStream();
                }
            } finally {
                inboundStreamSlots.release();
            }
        });
    }

    private void handleFin(YamuxFrame frame) {
        YamuxStream stream = streams.get(frame.streamId);
        if (stream != null) {
            stream.remoteClosed = true;
            stream.signalIncomingClosed();
        }
    }

    private void handleRst(YamuxFrame frame) {
        YamuxStream stream = streams.remove(frame.streamId);
        if (stream != null) {
            stream.terminate();
            notifyStreamsChanged();
        }
    }

    private void handleWindowUpdate(YamuxFrame frame) {
        if (frame.streamId == 0) {
            return;
        }
        YamuxStream stream = streams.get(frame.streamId);
        if (stream == null)
            return;

        stream.windowLock.lock();
        try {
            long updated = (long) stream.sendWindow + frame.length;
            stream.sendWindow = (int) Math.min(updated, Integer.MAX_VALUE);
            stream.windowAvailable.signalAll();
        } finally {
            stream.windowLock.unlock();
        }
    }

    /**
     * Called by a consumer after it read {@code bytes} from {@code stream};
     * replenishes the receive window and publishes an update if it has fallen
     * below half.
     */
    void onBytesConsumed(YamuxStream stream, int bytes) {
        int delta = stream.bytesConsumed(bytes);
        if (delta > 0 && !closed) {
            try {
                writeFrameLocked(new YamuxFrame(stream.streamId(), YamuxType.WINDOW_UPDATE,
                        YamuxFlag.NONE, delta));
            } catch (RuntimeException e) {
                if (!closed) {
                    throw e;
                }
            }
        }
    }

    private void handlePing(YamuxFrame frame) {
        if (frame.streamId != 0) {
            throw new RuntimeException("Invalid stream ID for PING frame: " + frame.streamId);
        }
        if (frame.flags.contains(YamuxFlag.SYN)) {
            writeFrameLocked(new YamuxFrame(0, YamuxType.PING, YamuxFlag.ACK.asSet(), frame.length));
        }
    }

    /** Sends a ping. Any other frame is as good as the answer to it. */
    @Override
    public boolean isResponsive(Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        synchronized (receiveMonitor) {
            long before = receivedFrames;
            // can block if the remote peer does not read anymore
            AppThreads.start("yamux-ping", () -> {
                try {
                    writeFrameLocked(new YamuxFrame(0, YamuxType.PING, YamuxFlag.SYN.asSet(), 0));
                } catch (RuntimeException e) {
                    LOG.debug("Could not send a ping", e);
                }
            });
            while (!closed && receivedFrames == before) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0)
                    return false;
                try {
                    TimeUnit.NANOSECONDS.timedWait(receiveMonitor, remaining);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return true;
                }
            }
            return !closed;
        }
    }

    private void handleGoAway(YamuxFrame frame) {
        if (frame.streamId != 0) {
            throw new RuntimeException("Invalid stream ID for GO_AWAY frame: " + frame.streamId);
        }
        closed = true;
    }

    // ---- write helpers ----

    void writeFrame(YamuxFrame frame) {
        writeFrameLocked(frame);
    }

    private void writeFrameLocked(YamuxFrame frame) {
        writerLock.lock();
        try {
            if (closed)
                throw new RuntimeException("Yamux connection is closed");
            YamuxFrameIO.writeFrame(out, frame);
        } finally {
            writerLock.unlock();
        }
    }

    // ---- stream lifecycle ----

    public YamuxStream openStream() {
        // The remote side closes the session unless the ids arrive in ascending order,
        // so no other thread may send its SYN in between
        writerLock.lock();
        try {
            long id = idGenerator.next();
            YamuxStream stream = new YamuxStream(id, this, true);
            streams.put(id, stream);
            notifyStreamsChanged();
            writeFrameLocked(new YamuxFrame(id, YamuxType.DATA, YamuxFlag.SYN.asSet(), 0));
            return stream;
        } finally {
            writerLock.unlock();
        }
    }

    private void notifyStreamsChanged() {
        synchronized (streamMonitor) {
            streamMonitor.notifyAll();
        }
    }

    /**
     * Waits until at least {@code count} streams are known on this session and
     * returns a snapshot. Returns early with fewer streams when the timeout
     * expires.
     */
    List<YamuxStream> awaitStreams(int count, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        synchronized (streamMonitor) {
            while (streams.size() < count) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0)
                    break;
                java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(streamMonitor, remaining);
            }
            return List.copyOf(streams.values());
        }
    }

    void doCloseForWriting(YamuxStream stream) {
        if (stream.closedForWriting) {
            return;
        }
        stream.closedForWriting = true;
        writeFrameLocked(new YamuxFrame(stream.streamId(), YamuxType.DATA, YamuxFlag.FIN.asSet(), 0));
    }

    void doReset(YamuxStream stream) {
        streams.remove(stream.streamId());
        stream.terminate();
        notifyStreamsChanged();
        try {
            writeFrameLocked(new YamuxFrame(stream.streamId(), YamuxType.DATA, YamuxFlag.RST.asSet(), 0));
        } catch (RuntimeException e) {
            if (!closed) {
                throw e;
            }
        }
    }

    void doCloseStream(YamuxStream stream) {
        streams.remove(stream.streamId());
        stream.terminateLocally();
        notifyStreamsChanged();
    }

    private void closeAllStreams() {
        for (YamuxStream stream : streams.values()) {
            stream.terminate();
        }
        streams.clear();
    }

    // ---- Session interface ----

    @SuppressWarnings({ "rawtypes", "unchecked" })
    @Override
    public <TInitiator> TInitiator createStream(
            List<ProtocolBinding<TInitiator, ?>> protocols) {
        return (TInitiator) createStreamHelper((List) protocols);
    }

    private <TInitiator, TResponder> TInitiator createStreamHelper(
            List<ProtocolBinding<TInitiator, TResponder>> protocols) {
        YamuxStream yamuxStream = openStream();
        try {
            Multistream<TInitiator, ?> ms = new Multistream<>(protocols);
            P2PStream p2pStream = yamuxStream.asP2PStream(true);
            Multistream.Result<TInitiator> result = ms.negotiateInitiator(p2pStream);
            return result.getController();
        } catch (RuntimeException e) {
            yamuxStream.resetStream();
            throw e;
        }
    }

    // ---- lifecycle ----

    public void close() {
        closed = true;
        synchronized (receiveMonitor) {
            receiveMonitor.notifyAll();
        }
        closeAllStreams();
        notifyStreamsChanged();
        try {
            in.close();
        } catch (RuntimeException ignored) {
        }
        try {
            out.close();
        } catch (RuntimeException ignored) {
        }
    }
}
