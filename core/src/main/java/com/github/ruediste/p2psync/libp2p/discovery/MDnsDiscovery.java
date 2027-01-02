package com.github.ruediste.p2psync.libp2p.discovery;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import javax.jmdns.JmDNS;
import javax.jmdns.ServiceEvent;
import javax.jmdns.ServiceInfo;
import javax.jmdns.ServiceListener;
import javax.jmdns.impl.DNSEntry;
import javax.jmdns.impl.DNSOutgoing;
import javax.jmdns.impl.DNSQuestion;
import javax.jmdns.impl.DNSRecord;
import javax.jmdns.impl.JmDNSImpl;
import javax.jmdns.impl.constants.DNSConstants;
import javax.jmdns.impl.constants.DNSRecordClass;
import javax.jmdns.impl.constants.DNSRecordType;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.libp2p.core.Discoverer;
import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.libp2p.core.PeerInfo;
import com.github.ruediste.p2psync.libp2p.core.PeerListener;
import com.github.ruediste.p2psync.libp2p.core.multiaddr.Multiaddr;
import com.github.ruediste.p2psync.libp2p.core.multiaddr.MultiaddrComponent;
import com.github.ruediste.p2psync.libp2p.core.multiaddr.Protocol;
import com.github.ruediste.p2psync.util.LoggedError;

/**
 * LAN peer discovery over multicast DNS (mDNS), advertising and discovering
 * libp2p peers under a service type such as
 * {@code _p2p-sync-discovery._udp.local.}.
 *
 * <p>
 * A Java port of {@code io.libp2p.discovery.MDnsDiscovery} (jvm-libp2p),
 * adapted to use the published {@code org.jmdns:jmdns} library. The advertised
 * service carries the base58 {@link PeerId} as both the instance name and the
 * TXT text, the TCP listen port in the SRV record, and the listen address as
 * A/AAAA records.
 *
 * <p>
 * One {@link JmDNS} instance is run per local interface the host's TCP servers
 * actually listen on. Each configured listening address is analyzed: a
 * wildcard address (e.g. {@code /ip4/0.0.0.0/...}) covers every qualifying
 * interface with an address of that IP family, a concrete address covers only
 * the interface owning that address. For wildcard listens, the interface set
 * is filtered per the mDNS chat guidance (skip down, non-multicast, loopback,
 * virtual, point-to-point,
 * docker/{@code br-}/{@code veth}/{@code tun}/{@code wg}
 * software interfaces and transient IPv4 link-local addresses). Interfaces are
 * re-enumerated periodically so that mDNS instances are started when new
 * interfaces appear and stopped when interfaces disappear. The {@code address}
 * constructor parameter restricts the management to a single address (used by
 * tests to pin discovery to loopback).
 */
public final class MDnsDiscovery implements Discoverer {

    private static final Logger LOG = LoggerFactory.getLogger(MDnsDiscovery.class);

    public static final String SERVICE_TAG = "_p2p-sync-discovery._udp";
    public static final String SERVICE_TAG_LOCAL = SERVICE_TAG + ".local.";
    public static final int QUERY_INTERVAL = 120;

    /** How often to re-enumerate network interfaces for new/removed ones. */
    private static final long POLL_INTERVAL_MS = 5_000;

    /**
     * Matches standard Docker, bridge, VPN, mobile data, and hypervisor interface
     * prefixes.
     */
    private static final Pattern IGNORED_IFACE_NAMES = Pattern.compile(
            "^(docker\\d+|veth.*|br-.*|virbr\\d+|bridge\\d+|tun\\d+|tap\\d+|wg\\d+|ppp\\d+"
                    + "|rmnet.*|ccmni.*|tailscale\\d+|zt.*|vboxnet\\d+|vmnet\\d+)",
            Pattern.CASE_INSENSITIVE);

    private static final boolean IS_ANDROID = "Dalvik".equals(System.getProperty("java.vm.name"));

    private final PeerId peerId;
    private final List<Multiaddr> listenAddresses;
    private final String serviceTag;
    private final Optional<InetAddress> address;

    private PeerListener newPeerFoundListener;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "mdns-discovery");
        t.setDaemon(true);
        return t;
    });

    /**
     * TXT property carrying the stable peer id, independent of the instance name.
     */
    private static final String PEER_ID_PROPERTY = "peerId";

    /**
     * Active JmDNS instances, keyed by the local interface address they are bound
     * to.
     */
    private final Map<InetAddress, ManagedInstance> instances = new LinkedHashMap<>();

    /** Resolved peers keyed by service instance name, for removal notifications. */
    private final Map<String, PeerInfo> knownPeers = new ConcurrentHashMap<>();

    /** When {@link #verify verifying} a peer, how often to look for its answer, and for how long. */
    private static final long VERIFY_INTERVAL_MS = 200;
    private static final int VERIFY_STEPS = 25;
    /** The steps of these in which the question is sent, as multicast packets are often lost. */
    private static final Set<Integer> VERIFY_QUERY_STEPS = Set.of(0, 5, 10, 15);
    /**
     * How often peers which did not answer are asked again. They could only have been
     * disconnected or asleep, and do not announce themselves afterwards.
     */
    private static final long MISSING_INTERVAL_MS = 60_000;
    /** For how long this is done. */
    private static final long MISSING_MAX_NANOS = TimeUnit.HOURS.toNanos(1);

    /** A peer being verified. Only used by {@link #executor}. */
    private static final class Verification {
        final CompletableFuture<Void> completed = new CompletableFuture<>();
        final long startMillis = System.currentTimeMillis();
        int step;
    }

    /** Only used by {@link #executor}. */
    private final Map<PeerId, Verification> verifications = new HashMap<>();
    /** The service instances which did not answer, with the time in nanoseconds. */
    private final Map<String, Long> missing = new ConcurrentHashMap<>();

    private ScheduledExecutorService poller;

    public MDnsDiscovery(PeerId peerId, List<Multiaddr> listenAddresses) {
        this(peerId, listenAddresses, SERVICE_TAG_LOCAL, Optional.empty());
    }

    public MDnsDiscovery(PeerId peerId, List<Multiaddr> listenAddresses, String serviceTag) {
        this(peerId, listenAddresses, serviceTag, Optional.empty());
    }

    public MDnsDiscovery(PeerId peerId, List<Multiaddr> listenAddresses, String serviceTag,
            Optional<InetAddress> address) {
        this.peerId = peerId;
        this.listenAddresses = List.copyOf(listenAddresses);
        this.serviceTag = serviceTag;
        this.address = address;
    }

    @Override
    public CompletableFuture<Void> start(PeerListener newPeerFoundListener) {
        this.newPeerFoundListener = Objects.requireNonNull(newPeerFoundListener);
        return CompletableFuture.runAsync(() -> {
            reconcile();
            poller = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "mdns-poll");
                t.setDaemon(true);
                return t;
            });
            poller.scheduleWithFixedDelay(() -> executor.execute(this::reconcile),
                    POLL_INTERVAL_MS, POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
            poller.scheduleWithFixedDelay(() -> executor.execute(this::queryMissing),
                    MISSING_INTERVAL_MS, MISSING_INTERVAL_MS, TimeUnit.MILLISECONDS);
        }, executor);
    }

    @Override
    public CompletableFuture<Void> stop() {
        return CompletableFuture.runAsync(() -> {
            if (poller != null) {
                poller.shutdownNow();
                poller = null;
            }
            for (InetAddress a : new ArrayList<>(instances.keySet())) {
                closeInstance(a);
            }
            knownPeers.clear();
            List.copyOf(verifications.values()).forEach(verification -> verification.completed.complete(null));
            // The executor is dedicated to this discoverer; release it once the
            // shutdown task itself has completed.
            executor.shutdown();
        }, executor);
    }

    // ------------------------------------------------------------------
    // Peers which disappeared without a goodbye
    // ------------------------------------------------------------------

    /**
     * The records of a peer remain in the cache of JmDNS for up to an hour. See RFC 6762,
     * section 10.4, for dropping them earlier if the peer cannot be reached.
     */
    @Override
    public CompletableFuture<Void> verify(PeerId peer) {
        try {
            return CompletableFuture.supplyAsync(() -> {
                Verification running = verifications.get(peer);
                if (running != null)
                    return running.completed;
                var verification = new Verification();
                verifications.put(peer, verification);
                verification.completed.whenComplete((ignored, e) -> verifications.remove(peer));
                continueVerifying(peer, verification);
                return verification.completed;
            }, executor).thenCompose(completed -> completed);
        } catch (RejectedExecutionException e) {
            // stopped
            return CompletableFuture.completedFuture(null);
        }
    }

    private void continueVerifying(PeerId peer, Verification verification) {
        try {
            if (!verification.completed.isDone() && !verifyStep(peer, verification))
                poller.schedule(() -> executor.execute(() -> continueVerifying(peer, verification)),
                        VERIFY_INTERVAL_MS, TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            verification.completed.completeExceptionally(e);
        }
    }

    /** Returns whether the verification has been completed. */
    private boolean verifyStep(PeerId peer, Verification verification) {
        var names = knownPeers.entrySet().stream().filter(entry -> entry.getValue().getPeerId().equals(peer))
                .map(Map.Entry::getKey).toList();
        boolean answered = false;
        for (String name : names)
            answered |= hasAnswered(name, verification.startMillis);
        if (names.isEmpty() || answered || verification.step == VERIFY_STEPS) {
            if (!answered)
                names.forEach(this::forget);
            verification.completed.complete(null);
            return true;
        }
        if (VERIFY_QUERY_STEPS.contains(verification.step))
            names.forEach(this::query);
        verification.step++;
        return false;
    }

    /** The SRV records of a service instance which are cached. */
    private List<DNSRecord.Service> cachedServices(ManagedInstance instance, String name) {
        return instance.dns.getCache().getDNSEntryList(qualifiedName(name)).stream()
                .filter(DNSRecord.Service.class::isInstance).map(DNSRecord.Service.class::cast).toList();
    }

    private String qualifiedName(String name) {
        return name + "." + serviceTag;
    }

    private boolean hasAnswered(String name, long sinceMillis) {
        boolean answered = false;
        for (var instance : instances.values()) {
            for (var service : cachedServices(instance, name)) {
                // the time is also set when a goodbye is received, but the record then expires soon
                if (service.getCreated() < sinceMillis || service.getTTL() <= DNSConstants.RECORD_EXPIRY_DELAY)
                    continue;
                answered = true;
                // the listener might not have been called yet
                updatePort(name, service.getPort());
            }
        }
        return answered;
    }

    /** Known answers are not sent along, so a peer which is still there responds. */
    private void query(String name) {
        for (var instance : instances.values()) {
            try {
                var message = new DNSOutgoing(DNSConstants.FLAGS_QR_QUERY);
                message.addQuestion(DNSQuestion.newQuestion(qualifiedName(name), DNSRecordType.TYPE_SRV,
                        DNSRecordClass.CLASS_IN, DNSRecordClass.NOT_UNIQUE));
                instance.dns.send(message);
            } catch (IOException e) {
                LOG.debug("Could not send an mDNS query for {}", name, e);
            }
        }
    }

    /** Also drops the cached records. Otherwise, the peer would not be reported when it comes back. */
    private void forget(String name) {
        missing.put(name, System.nanoTime());
        PeerInfo info = knownPeers.remove(name);
        if (info != null) {
            LOG.debug("Peer {} did not answer", info.getPeerId());
            peerLost(info);
        }
        for (var instance : instances.values()) {
            var cache = instance.dns.getCache();
            var entries = new ArrayList<DNSEntry>(cache.getDNSEntryList(qualifiedName(name)));
            for (DNSEntry entry : cache.getDNSEntryList(serviceTag)) {
                if (entry instanceof DNSRecord.Pointer pointer
                        && name.equals(pointer.getServiceInfo().getName()))
                    entries.add(entry);
            }
            for (DNSEntry entry : entries) {
                if (entry instanceof DNSRecord entryRecord)
                    entryRecord.setTTL(0);
            }
            instance.dns.cleanCache();
        }
    }

    /** The answers are processed like any other announcement. */
    void queryMissing() {
        missing.values().removeIf(since -> System.nanoTime() - since > MISSING_MAX_NANOS);
        missing.keySet().forEach(this::query);
    }

    /**
     * Reports the new port of a known peer. Peers listen on another one each time they are
     * started.
     */
    private void updatePort(String name, int port) {
        PeerInfo updated;
        synchronized (knownPeers) {
            PeerInfo known = knownPeers.get(name);
            if (known == null)
                return;
            updated = new PeerInfo(known.getPeerId(), known.getAddresses().stream()
                    .map(address -> withPort(address, port)).distinct().toList());
            if (updated.getAddresses().equals(known.getAddresses()))
                return;
            knownPeers.put(name, updated);
        }
        peerFound(updated);
    }

    private static Multiaddr withPort(Multiaddr address, int port) {
        InetAddress ip = firstIp(address);
        return new Multiaddr((ip instanceof Inet4Address ? "/ip4/" : "/ip6/") + ip.getHostAddress() + "/tcp/" + port);
    }

    private void closeInstance(InetAddress a) {
        ManagedInstance m = instances.remove(a);
        if (m == null) {
            return;
        }
        // Note: JmDNS.close() already unregisters all services (sending goodbye
        // packets) and waits for the canceling state machine to finish; an
        // explicit unregisterAllServices() would duplicate that work.
        try {
            m.dns.close();
            LOG.debug("Stopped mDNS instance on {}", a);
        } catch (Exception e) {
            LOG.warn("Error closing mDNS instance on {}", a, e);
        }
    }

    private void peerFound(PeerInfo peerInfo) {
        try {
            newPeerFoundListener.peerFound(peerInfo);
        } catch (RuntimeException e) {
            LOG.warn("Peer listener failed for {}", peerInfo.getPeerId(), e);
        }
    }

    private void peerLost(PeerInfo peerInfo) {
        try {
            newPeerFoundListener.peerLost(peerInfo);
        } catch (RuntimeException e) {
            LOG.warn("Peer removal listener failed for {}", peerInfo.getPeerId(), e);
        }
    }

    /**
     * Determines the currently wanted set of (interface address -&gt; TCP ports)
     * and reconciles the running {@link JmDNS} instances against it: instances for
     * interfaces that vanished are stopped, instances are started or recreated for
     * addresses that are new or changed.
     *
     * <p>
     * Runs on the single-threaded {@link #executor}, so it is serialized with
     * {@link #start} and {@link #stop}.
     */
    private void reconcile() {
        Map<InetAddress, Set<Integer>> wanted;
        try {
            wanted = computeWanted();
        } catch (RuntimeException e) {
            LOG.warn("Failed to analyze listen addresses; skipping mDNS reconcile", e);
            return;
        }

        for (InetAddress a : new ArrayList<>(instances.keySet())) {
            if (!wanted.containsKey(a)) {
                closeInstance(a);
            }
        }
        for (Map.Entry<InetAddress, Set<Integer>> e : wanted.entrySet()) {
            ManagedInstance m = instances.get(e.getKey());
            if (m == null || !m.ports.equals(e.getValue())) {
                closeInstance(e.getKey());
                startInstance(e.getKey(), e.getValue());
            }
        }
    }

    /**
     * Computes, for every network interface the host's TCP servers are listening
     * on, the set of TCP listen ports that are reachable at that interface.
     */
    Map<InetAddress, Set<Integer>> computeWanted() {
        Map<InetAddress, Set<Integer>> wanted = new LinkedHashMap<>();
        Set<InetAddress> usable = usableAddresses();
        for (Multiaddr listenAddr : listenAddresses) {
            InetAddress listenIp = firstIp(listenAddr);
            MultiaddrComponent tcp = listenAddr.getFirstComponent(Protocol.TCP);
            if (listenIp == null || tcp == null) {
                continue;
            }
            int port = tcp.getIntValue();
            boolean wildcard = isWildcard(listenAddr);
            if (address.isPresent()) {
                if (covers(listenIp, address.get())) {
                    wanted.computeIfAbsent(address.get(), k -> new LinkedHashSet<>()).add(port);
                }
            } else {
                for (InetAddress local : listInterfaceAddresses()) {
                    if (!covers(listenIp, local)) {
                        continue;
                    }
                    // For the classic <0.0.0.0/::> wildcard listen the TCP server covers a
                    // broad set of interfaces; only advertise on the ones worth it per the
                    // mDNS chat guidance (no docker/VPN/loopback/link-local noise).
                    if (wildcard && !usable.contains(local)) {
                        continue;
                    }
                    wanted.computeIfAbsent(local, k -> new LinkedHashSet<>()).add(port);
                }
            }
        }
        return wanted;
    }

    /**
     * Returns true if an address the TCP server is bound to (possibly a wildcard
     * like {@code 0.0.0.0}) also serves the given local interface address.
     */
    static boolean covers(InetAddress listenIp, InetAddress ifaceIp) {
        if (listenIp instanceof Inet4Address != ifaceIp instanceof Inet4Address) {
            return false;
        }
        return isWildcardAddress(listenIp) || listenIp.equals(ifaceIp);
    }

    private static boolean isWildcardAddress(InetAddress address) {
        if (address.isAnyLocalAddress()) {
            return true;
        }
        // Some JDKs/providers don't report 0.0.0.0 / :: as any-local, so also
        // check the raw bytes explicitly.
        for (byte b : address.getAddress()) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * The set of local interface addresses worth advertising on, applying the
     * interface filter from the mDNS chat: interfaces that are up, multicast
     * capable, not loopback/virtual/point-to-point, not a docker/br/veth/tun/wg
     * software interface, and (on Linux) backed by physical hardware.
     */
    Set<InetAddress> usableAddresses() {
        Set<InetAddress> out = new LinkedHashSet<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!isUsableInterface(ni)) {
                    continue;
                }
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    // Skip transient IPv4 link-local (169.254.x.x assigned before DHCP) and
                    // loopback. IPv6 link-local (fe80::) is kept: it is stable per-interface
                    // and multicast-capable.
                    if (a instanceof Inet4Address && (a.isLinkLocalAddress() || a.isLoopbackAddress())) {
                        continue;
                    }
                    out.add(a);
                }
            }
        } catch (SocketException e) {
            throw new RuntimeException(e);
        }
        return out;
    }

    private static boolean isUsableInterface(NetworkInterface ni) {
        try {
            if (!ni.isUp() || !ni.supportsMulticast() || ni.isVirtual() || ni.isPointToPoint()) {
                return false;
            }
            String name = ni.getName();
            if (IGNORED_IFACE_NAMES.matcher(name).find()) {
                return false;
            }
            // On Linux, physical devices (PCI, USB, SoC) link to
            // /sys/class/net/<name>/device;
            // software interfaces (bridges, docker, veth) lack this entry.
            // Android does not allow applications to read it.
            if (!IS_ANDROID && System.getProperty("os.name", "").toLowerCase().contains("linux")
                    && !Files.exists(Paths.get("/sys/class/net", name, "device"))) {
                return false;
            }
            return true;
        } catch (SocketException e) {
            return false;
        }
    }

    private void startInstance(InetAddress a, Set<Integer> ports) {
        try {
            var dns = new PortReportingJmDns(a);
            try {
                String peerIdStr = peerId.toBase58();
                for (int port : ports) {
                    dns.registerService(ServiceInfo.create(serviceTag, peerIdStr, port, 0, 0,
                            Map.of(PEER_ID_PROPERTY, peerIdStr)));
                }
                dns.addServiceListener(serviceTag, new Listener());
            } catch (Exception e) {
                try {
                    dns.close();
                } catch (Exception ignore) {
                    // ignore secondary close failure
                }
                throw e;
            }
            instances.put(a, new ManagedInstance(ports, dns));
            LOG.debug("Started mDNS instance on {} (ports {})", a, ports);
        } catch (Exception e) {
            LOG.warn("Failed to start mDNS instance on {}: {}", a, new LoggedError(e));
        }
    }

    private static InetAddress firstIp(Multiaddr a) {
        for (MultiaddrComponent c : a.getComponents()) {
            if (c.getProtocol() == Protocol.IP4 || c.getProtocol() == Protocol.IP6) {
                try {
                    return InetAddress.getByAddress(c.getValue());
                } catch (UnknownHostException e) {
                    return null;
                }
            }
        }
        return null;
    }

    private static List<InetAddress> listInterfaceAddresses() {
        try {
            List<InetAddress> out = new ArrayList<>();
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    out.add(ia.getAddress());
                }
            }
            return out;
        } catch (SocketException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Expands a wildcard listen address (e.g. {@code /ip6/::/tcp/4001}) into one
     * concrete address per interface. Non-wildcard addresses are returned as-is
     * (minus any superfluous {@code /p2p} component).
     */
    public List<Multiaddr> expandWildcardAddresses(Multiaddr addr) {
        if (!isWildcard(addr)) {
            List<MultiaddrComponent> comps = addr.getComponents().stream()
                    .filter(c -> c.getProtocol() != Protocol.P2P)
                    .toList();
            return List.of(new Multiaddr(comps));
        }
        if (addr.has(Protocol.IP4)) {
            return listNetworkAddresses(false, addr);
        }
        if (addr.has(Protocol.IP6)) {
            return listNetworkAddresses(true, addr);
        }
        return List.of();
    }

    public List<Multiaddr> listNetworkAddresses(boolean includeIp6, Multiaddr addr) {
        List<Multiaddr> result = new ArrayList<>();
        for (InetAddress ip : listInterfaceAddresses()) {
            if (!includeIp6 && !(ip instanceof Inet4Address)) {
                continue;
            }
            List<MultiaddrComponent> comps = new ArrayList<>();
            comps.add(new MultiaddrComponent(
                    ip instanceof Inet4Address ? Protocol.IP4 : Protocol.IP6, ip.getAddress()));
            for (MultiaddrComponent c : addr.getComponents()) {
                if (c.getProtocol() != Protocol.IP4 && c.getProtocol() != Protocol.IP6
                        && c.getProtocol() != Protocol.P2P) {
                    comps.add(c);
                }
            }
            result.add(new Multiaddr(comps));
        }
        return result;
    }

    public static boolean isWildcard(Multiaddr addr) {
        InetAddress ip = firstIp(addr);
        return ip != null && isWildcardAddress(ip);
    }

    static int listenPort(List<Multiaddr> listenAddresses) {
        Multiaddr addr = listenAddresses.stream()
                .filter(a -> a.has(Protocol.IP4))
                .findFirst()
                .orElseGet(() -> listenAddresses.stream()
                        .filter(a -> a.has(Protocol.IP6))
                        .findFirst()
                        .orElse(null));
        if (addr == null) {
            throw new IllegalStateException("No IP4/IP6 listen address found in " + listenAddresses);
        }
        MultiaddrComponent tcp = addr.getFirstComponent(Protocol.TCP);
        if (tcp == null) {
            throw new IllegalStateException("Listen address " + addr + " has no TCP component");
        }
        return tcp.getIntValue();
    }

    /**
     * Receives fully-resolved service announcements and turns each into a
     * {@link PeerInfo}, forwarded to the {@link PeerListener} passed to
     * {@link #start}.
     */
    private final class Listener implements ServiceListener {

        @Override
        public void serviceAdded(ServiceEvent event) {
            // Resolution (and thus peerFound) happens in serviceResolved.
        }

        @Override
        public void serviceRemoved(ServiceEvent event) {
            PeerInfo info = knownPeers.remove(event.getName());
            if (info != null) {
                peerLost(info);
            }
        }

        @Override
        public void serviceResolved(ServiceEvent event) {
            ServiceInfo info = event.getInfo();
            if (info == null) {
                return;
            }
            PeerId peerId = peerIdOf(info);
            if (peerId == null) {
                return;
            }
            int port = info.getPort();
            List<Multiaddr> addrs = new ArrayList<>();
            for (Inet4Address a : info.getInet4Addresses()) {
                addUniqueAddr(addrs, "/ip4/" + a.getHostAddress() + "/tcp/" + port);
            }
            for (Inet6Address a : info.getInet6Addresses()) {
                addUniqueAddr(addrs, "/ip6/" + a.getHostAddress() + "/tcp/" + port);
            }
            if (addrs.isEmpty()) {
                return;
            }
            PeerInfo peerInfo = new PeerInfo(peerId, addrs);
            missing.remove(event.getName());
            synchronized (knownPeers) {
                knownPeers.put(event.getName(), peerInfo);
            }
            peerFound(peerInfo);
        }

        /**
         * Resolves the peer id from the stable TXT property. The instance name
         * is only used as a fallback: JmDNS may rename a conflicting instance
         * (for example to {@code <peerId> (2)}), and a TXT/name mismatch must
         * be rejected.
         */
        private PeerId peerIdOf(ServiceInfo info) {
            PeerId fromTxt = parsePeerId(info.getPropertyString(PEER_ID_PROPERTY));
            PeerId fromName = parsePeerId(info.getName());
            if (fromTxt != null && fromName != null && !fromTxt.equals(fromName)) {
                LOG.warn("Ignoring mDNS peer with inconsistent identity: TXT {} vs instance '{}'",
                        fromTxt, info.getName());
                return null;
            }
            if (fromTxt != null) {
                return fromTxt;
            }
            if (fromName != null) {
                return fromName;
            }
            LOG.warn("Ignoring mDNS peer without a valid peer id (instance '{}')", info.getName());
            return null;
        }

        private PeerId parsePeerId(String value) {
            if (value == null || value.isEmpty()) {
                return null;
            }
            try {
                return PeerId.fromBase58(value);
            } catch (RuntimeException e) {
                return null;
            }
        }

        private void addUniqueAddr(List<Multiaddr> addrs, String s) {
            Multiaddr m = new Multiaddr(s);
            if (!addrs.contains(m)) {
                addrs.add(m);
            }
        }
    }

    /**
     * JmDNS does not call {@link ServiceListener#serviceResolved} if only the port of a service
     * has changed: to omit repeated events, its {@code ListenerStatus} compares the name, the text
     * and the addresses, but not the port. This happens if a peer is started again without having
     * said goodbye.
     */
    private final class PortReportingJmDns extends JmDNSImpl {
        PortReportingJmDns(InetAddress address) throws IOException {
            super(address, null);
        }

        /** Called after a record in the cache has changed. */
        @Override
        public void updateRecord(long now, DNSRecord changed, Operation operation) {
            super.updateRecord(now, changed, operation);
            if (operation != Operation.Update || !(changed instanceof DNSRecord.Service service))
                return;
            String suffix = "." + serviceTag;
            String name = service.getName();
            if (name.regionMatches(true, name.length() - suffix.length(), suffix, 0, suffix.length()))
                updatePort(name.substring(0, name.length() - suffix.length()), service.getPort());
        }
    }

    private static final class ManagedInstance {
        final Set<Integer> ports;
        final JmDNSImpl dns;

        ManagedInstance(Set<Integer> ports, JmDNSImpl dns) {
            this.ports = Set.copyOf(ports);
            this.dns = dns;
        }
    }
}