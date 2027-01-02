package com.github.ruediste.p2psync.libp2p.discovery;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.libp2p.core.multiaddr.Multiaddr;

/**
 * Another device running {@link MDnsDiscovery} on the loopback interface. It is a separate process,
 * so it can be killed without saying goodbye. Nothing listens on the port it announces.
 */
public final class MDnsPeerProcess implements AutoCloseable {
    private final Process process;

    public MDnsPeerProcess(PeerId peer, int port, String serviceTag) throws IOException {
        process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                System.getProperty("java.class.path"), MDnsPeerProcess.class.getName(), peer.toBase58(),
                Integer.toString(port), serviceTag)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
    }

    public void kill() throws InterruptedException {
        process.destroyForcibly().waitFor();
    }

    /** Suspends the process using "STOP", and resumes it using "CONT". */
    void signal(String name) throws Exception {
        new ProcessBuilder("kill", "-" + name, Long.toString(process.pid())).inheritIO().start().waitFor();
    }

    /** Says goodbye. */
    void stop() throws Exception {
        process.getOutputStream().close();
        if (!process.waitFor(20, TimeUnit.SECONDS))
            throw new IllegalStateException("Not stopped");
    }

    @Override
    public void close() throws InterruptedException {
        kill();
    }

    public static void main(String[] args) throws Exception {
        var discovery = new MDnsDiscovery(PeerId.fromBase58(args[0]),
                List.of(new Multiaddr("/ip4/127.0.0.1/tcp/" + args[1])), args[2],
                Optional.of(InetAddress.getByName("127.0.0.1")));
        discovery.start(peer -> {
        }).get();
        // until the input is closed, also if the process of the test ends
        System.in.read();
        discovery.stop().get();
        System.exit(0);
    }
}
