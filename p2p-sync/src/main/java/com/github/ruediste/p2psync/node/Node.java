package com.github.ruediste.p2psync.node;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

import com.github.ruediste.p2psync.identity.NodeId;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.libp2p.core.Host;
import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.libp2p.core.multiaddr.Multiaddr;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.libp2p.crypto.PubKey;
import com.github.ruediste.p2psync.libp2p.crypto.keys.Ed25519PrivateKey;
import com.github.ruediste.p2psync.libp2p.host.HostBuilder;
import com.github.ruediste.p2psync.libp2p.security.CryptoUtils;
import com.github.ruediste.p2psync.proto.Sync;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.syncunit.ActiveNodeSet;
import com.github.ruediste.p2psync.syncunit.CombinedOperationTree;
import com.github.ruediste.p2psync.syncunit.GuidMapper;
import com.github.ruediste.p2psync.syncunit.Operation;
import com.github.ruediste.p2psync.syncunit.OperationId;
import com.github.ruediste.p2psync.syncunit.OperationIndex;
import com.github.ruediste.p2psync.syncunit.OperationTree;
import com.github.ruediste.p2psync.syncunit.PartialOperationStore;
import com.github.ruediste.p2psync.syncunit.SyncUnitAuthorization;
import com.github.ruediste.p2psync.syncunit.SyncUnitId;
import com.github.ruediste.p2psync.syncunit.Transfer;
import com.github.ruediste.p2psync.syncunit.UnitRootStore;
import com.github.ruediste.p2psync.syncunit.user.UserInbox;

public class Node implements AutoCloseable {
    private static final String USER_KEY_CLIPBOARD_PREFIX = "p2p-sync-user-key:v1:";
    private static final int BLOB_ROOT_HANDLE_ID = 1;
    public PeerId peerId;
    private PrivKey peerPrivateKey;
    public DataStorage dataStorage;
    // todo: for just a single binary blob, which is replaced on every write, a
    // linked list of
    // blocks would be simpler and more efficient
    public BlobStorage storage;
    private UnitRootStore unitRoots;
    private SyncUnitRegistry syncUnits;
    public Map<UserId, NodeUserData> users = new HashMap<>();
    public Network network;
    long clock;
    private NodeId nodeId;
    private String nodeKey;
    private Path temporaryDataFile;
    private boolean restoringState;
    private Host remoteHost;
    private UserSyncProtocol remoteSyncProtocol;
    private String remoteListenAddress;
    private boolean remoteDiscoverMdns;
    private boolean remotePaused;
    private final Map<PeerId, List<Multiaddr>> remoteAddresses = new HashMap<>();

    public Node(Network network) {
        this(network, createTemporaryDataFile(), true);
    }

    public Node(Network network, Path dataFile) {
        this(network, requireDataFile(dataFile), false);
    }

    /**
     * Registers the root handles of a node data file on the given storage, so
     * that read-only inspection tools can traverse its contents.
     */
    public static void registerStorageCheckHandles(DataStorage storage) {
        new BlobStorage(storage, BLOB_ROOT_HANDLE_ID);
        new UnitRootStore(storage);
        SyncUnitRegistry.registerStorageCheckHandles(storage);
    }

    private Node(Network network, Path dataFile, boolean temporary) {
        this.network = java.util.Objects.requireNonNull(network);
        peerPrivateKey = Ed25519PrivateKey.generateKeyPair();
        peerId = PeerId.fromPubKey(peerPrivateKey.publicKey());
        nodeId = NodeId.fromPublicKey(peerPrivateKey.publicKey());
        nodeKey = nodeId.hex();
        temporaryDataFile = temporary ? dataFile : null;
        dataStorage = new DataStorage();
        storage = new BlobStorage(dataStorage, BLOB_ROOT_HANDLE_ID);
        unitRoots = new UnitRootStore(dataStorage);
        syncUnits = new SyncUnitRegistry(this);
        try {
            dataStorage.open(dataFile.toString());
            storage.restoreRoot();
            unitRoots.restoreRoot();
            var stateBytes = storage.get(BlobStorage.NODE_STATE_ID);
            if (stateBytes.isEmpty()) {
                network.nodes.put(peerId, this);
                persistState();
            } else {
                restoreState(Sync.NodeStateProto.parseFrom(stateBytes.get()));
            }
        } catch (com.google.protobuf.InvalidProtocolBufferException e) {
            dataStorage.close();
            throw new IllegalStateException("Invalid persisted node state", e);
        } catch (RuntimeException | Error failure) {
            network.nodes.remove(peerId, this);
            dataStorage.close();
            throw failure;
        }
    }

    public synchronized List<Multiaddr> startRemote(String listenAddress, boolean discoverMdns) {
        if (remoteHost != null)
            return remoteHost.network().listenAddresses();
        remoteListenAddress = listenAddress;
        remoteDiscoverMdns = discoverMdns;
        remotePaused = false;
        return buildAndStartRemote();
    }

    private List<Multiaddr> buildAndStartRemote() {
        remoteSyncProtocol = new UserSyncProtocol(this::handleRemoteSyncRequest);
        var builder = new HostBuilder()
                .privateKey(peerPrivateKey)
                .listenAddress(remoteListenAddress)
                .protocolHandler(remoteSyncProtocol)
                .discoverMdns(remoteDiscoverMdns);
        remoteHost = builder.build();
        remoteHost.start().join();
        remoteAddresses.forEach((peer, addresses) -> addresses.forEach(
                address -> remoteHost.addressBook().addAddrs(peer, 86_400_000L, address)));
        return remoteHost.network().listenAddresses();
    }

    public synchronized void pauseRemote() {
        if (remoteListenAddress == null)
            throw new IllegalStateException("Remote networking has not been started");
        if (remotePaused)
            return;
        remotePaused = true;
        if (remoteHost != null) {
            remoteHost.stop().join();
            remoteHost = null;
        }
        remoteSyncProtocol = null;
    }

    public synchronized List<Multiaddr> resumeRemote() {
        if (remoteListenAddress == null)
            throw new IllegalStateException("Remote networking has not been started");
        if (!remotePaused)
            return remoteHost == null ? List.of() : remoteHost.network().listenAddresses();
        remotePaused = false;
        return buildAndStartRemote();
    }

    public synchronized boolean isRemotePaused() {
        return remotePaused;
    }

    public synchronized boolean isRemoteStarted() {
        return remoteListenAddress != null;
    }

    public synchronized List<Multiaddr> remoteListenAddresses() {
        return remoteHost == null ? List.of() : List.copyOf(remoteHost.network().listenAddresses());
    }

    public synchronized void addRemoteAddress(PeerId peerId, Multiaddr address) {
        if (remoteHost == null && !remotePaused)
            throw new IllegalStateException("Start remote networking before adding peer addresses");
        remoteAddresses.compute(peerId, (key, previous) -> {
            var result = new java.util.ArrayList<>(previous == null ? List.of() : previous);
            if (!result.contains(address))
                result.add(address);
            if (remoteHost != null)
                remoteHost.addressBook().addAddrs(peerId, 86_400_000L, address);
            return List.copyOf(result);
        });
    }

    public synchronized void addRemotePeer(PeerId peerId) {
        if (remoteHost == null && !remotePaused)
            throw new IllegalStateException("Start remote networking before adding peers");
        remoteAddresses.putIfAbsent(peerId, List.of());
    }

    Sync.RemoteSyncResponseProto exchangeRemote(PeerId peerId, Sync.RemoteSyncRequestProto request) {
        if (remoteHost == null)
            throw new IllegalStateException("Remote networking has not been started");
        var addresses = remoteHost.addressBook().getAddrs(peerId);
        if (addresses.isEmpty())
            addresses = remoteAddressesFor(peerId);
        if (addresses.isEmpty())
            throw new IllegalArgumentException("No known address for remote peer " + peerId);
        Multiaddr[] dialAddresses = addresses.toArray(Multiaddr[]::new);
        Connection connection = remoteHost.network().connections().stream()
                .filter(existing -> existing.secureSession().getRemoteId().equals(peerId))
                .findFirst()
                .orElseGet(() -> remoteHost.network().connect(peerId, dialAddresses).join());
        try (var controller = remoteHost.newStream(List.of(remoteSyncProtocol), connection)) {
            try {
                return Sync.RemoteSyncResponseProto.parseFrom(controller.exchange(request.toByteArray()));
            } catch (com.google.protobuf.InvalidProtocolBufferException e) {
                throw new IllegalArgumentException("Invalid response from remote sync peer", e);
            }
        }
    }

    private byte[] handleRemoteSyncRequest(PeerId remotePeerId, byte[] bytes) {
        Sync.RemoteSyncResponseProto response;
        synchronized (this) {
            response = buildRemoteSyncResponse(remotePeerId, bytes);
        }
        return response.toByteArray();
    }

    private Sync.RemoteSyncResponseProto buildRemoteSyncResponse(PeerId remotePeerId, byte[] bytes) {
        try {
            var request = Sync.RemoteSyncRequestProto.parseFrom(bytes);
            String remoteNodeKey = nodeKeyFor(remotePeerId);
            NodeId remoteNodeId = NodeId.fromBytes(parseNodeKey(remoteNodeKey));

            if (!request.getJoiningNodeId().isEmpty()) {
                Node.parseNodeKey(request.getJoiningNodeId());
                if (!request.getJoiningNodeId().equals(remoteNodeKey)) {
                    throw new IllegalArgumentException("joiningNodeId does not match authenticated peer");
                }
            }

            if (request.hasDirectMessage()) {
                var delivery = request.getDirectMessage();
                var senderId = UserId.fromBytes(delivery.getSenderUserId().toByteArray());
                var senderPublicKey = PubKey.from(request.getRequesterUserPublicKey().toByteArray());
                if (!senderId.equals(UserId.fromPublicKey(senderPublicKey))
                        || !hasValidRequesterSignature(request, senderPublicKey)) {
                    return Sync.RemoteSyncResponseProto.newBuilder().setNodeClock(clock)
                            .setDirectMessageStored(false).build();
                }
                var stored = delivery.getOperation();
                var operationId = new OperationId(stored.getLamportClock(),
                        NodeId.fromBytes(stored.getNodeId().toByteArray()));
                var operation = new Operation(operationId, stored.getPayload().toByteArray(),
                        stored.getSignature().toByteArray());
                boolean messageStored = storeIncomingMessage(operation, senderPublicKey, senderId);
                return Sync.RemoteSyncResponseProto.newBuilder().setNodeClock(clock)
                        .setDirectMessageStored(messageStored).build();
            }
            if (!request.getSyncUnitId().isEmpty())
                return syncUnits.handleRemoteRequest(request, remoteNodeId);
            UserId userId = UserId.fromBytes(request.getUserId().toByteArray());
            if (request.getUserLookup())
                return Sync.RemoteSyncResponseProto.newBuilder().setNodeClock(clock)
                        .setUserFound(users.containsKey(userId)).build();
            NodeUserData data = users.get(userId);
            PubKey requesterPublicKey = PubKey.from(request.getRequesterUserPublicKey().toByteArray());
            if (!userId.equals(UserId.fromPublicKey(requesterPublicKey))
                    || !hasValidRequesterSignature(request, requesterPublicKey))
                return Sync.RemoteSyncResponseProto.newBuilder().setNodeClock(clock).setUserFound(false).build();
            var response = Sync.RemoteSyncResponseProto.newBuilder().setUserFound(data != null).setNodeClock(clock);
            if (data == null)
                return response.build();
            if (request.getJoiningNodeId().isEmpty()
                    && !data.activeNodeSet.nodes.contains(remoteNodeId)) {
                return Sync.RemoteSyncResponseProto.newBuilder().setNodeClock(clock).setUserFound(false).build();
            }
            response.setActiveNodeSet(data.activeNodeSet.toProto());
            if (data.homeSyncUnitId != null)
                response.setHomeSyncUnitId(com.google.protobuf.ByteString.copyFrom(data.homeSyncUnitId.bytes()));
            SyncUnitId requestedUnitId = request.getOperationSyncUnitId().isEmpty()
                    ? null
                    : SyncUnitId.fromBytes(request.getOperationSyncUnitId().toByteArray());
            if (request.getIncludeHistory()) {
                data.maxOperationClocks.forEach((unitId, clocks) -> clocks.forEach((source, operationClock) ->
                        response.addMaxOperationClock(Sync.OperationClockProto.newBuilder()
                                .setSyncUnitId(com.google.protobuf.ByteString.copyFrom(unitId.bytes()))
                                .setNodeId(source).setClock(operationClock))));
            } else {
                if (requestedUnitId == null)
                    throw new IllegalArgumentException("User operation sync request has no SyncUnit ID");
                data.maxOperationClock(requestedUnitId).forEach((source, operationClock) ->
                        response.addMaxOperationClock(Sync.OperationClockProto.newBuilder()
                                .setSyncUnitId(com.google.protobuf.ByteString.copyFrom(requestedUnitId.bytes()))
                                .setNodeId(source).setClock(operationClock)));
            }
            if (request.getIncludeHistory()) {
                response.addAllContacts(data.contacts.toProto());
                try {
                    var treeState = Sync.UserTreeStateProto.parseFrom(data.fileSystem.serializeState());
                    response.setFileTreeRootId(treeState.getRootId())
                            .setFileTreeStatus(treeState.getStatusMessage())
                            .addAllFileTreeEntries(treeState.getEntriesList());
                } catch (com.google.protobuf.InvalidProtocolBufferException e) {
                    throw new IllegalStateException("Invalid file-tree snapshot", e);
                }
            } else if (requestedUnitId != null) {
                data.operationLog(requestedUnitId);
                var fromClock = new TreeMap<String, Long>();
                request.getFromClockList().forEach(entry -> fromClock.put(entry.getNodeId(), entry.getClock()));
                var offsets = new HashMap<String, Integer>();
                request.getOffsetsList().forEach(entry -> offsets.put(entry.getNodeId(), entry.getOffset()));
                var transfer = data.serveOne(requestedUnitId, fromClock, offsets,
                        Math.max(1, request.getByteBudget()));
                if (transfer != null)
                    response.setTransfer(Sync.RemoteOperationTransferProto.newBuilder()
                            .setLamportClock(transfer.id.clock)
                            .setNodeId(com.google.protobuf.ByteString.copyFrom(transfer.id.nodeId.bytes()))
                            .setTotalLength(transfer.totalLength)
                            .setOffset(transfer.offset)
                            .setBytes(com.google.protobuf.ByteString.copyFrom(transfer.bytes))
                            .setSignature(com.google.protobuf.ByteString.copyFrom(transfer.signature))
                            .setComplete(transfer.complete)
                            .setSyncUnitId(com.google.protobuf.ByteString.copyFrom(transfer.syncUnitId.bytes())));
            }
            if (!request.getJoiningNodeId().isEmpty()
                    && data.activeNodeSet.nodes.add(NodeId.fromBytes(parseNodeKey(request.getJoiningNodeId())))) {
                data.activeNodeSet.setVersion(nodeId, nextClock());
                persistState();
            }
            return response.build();
        } catch (com.google.protobuf.InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("Invalid remote sync request", e);
        }
    }

    private static Path createTemporaryDataFile() {
        try {
            return Files.createTempFile("p2p-sync-node-", ".db");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path requireDataFile(Path dataFile) {
        if (dataFile == null)
            throw new IllegalArgumentException("A persistent data file is required");
        return dataFile;
    }

    public static class Network {
        public Map<PeerId, Node> nodes = new java.util.concurrent.ConcurrentHashMap<>();

        public Set<PeerId> getPeersForUser(UserId userId) {
            return nodes.values().stream().filter(x -> x.hostsUser(userId)).map(x -> x.peerId)
                    .collect(Collectors.toSet());
        }
    }

    public synchronized boolean hostsUser(UserId userId) {
        return users.containsKey(userId);
    }

    /** The sync units hosted by this node. */
    public SyncUnitRegistry syncUnits() {
        return syncUnits;
    }

    UnitRootStore unitRoots() {
        return unitRoots;
    }

    private synchronized List<Multiaddr> remoteAddressesFor(PeerId peerId) {
        return remoteAddresses.getOrDefault(peerId, List.of());
    }

    private synchronized List<PeerId> configuredRemotePeers() {
        return List.copyOf(remoteAddresses.keySet());
    }

    /** The remote peers worth probing: those in the address book and the configured ones. */
    synchronized TreeSet<PeerId> remotePeerCandidates() {
        var candidates = new TreeSet<PeerId>(PeerId::compareTo);
        if (remoteHost != null)
            candidates.addAll(remoteHost.addressBook().getPeerIds());
        candidates.addAll(configuredRemotePeers());
        candidates.remove(peerId);
        return candidates;
    }

    public static class NodeUserData {
        public PrivKey userKey;
        public String localName;
        final Set<String> participatingSyncUnitIds = new TreeSet<>();
        OperationTree userOperationTree;
        OperationTree userLocalOperationTree;
        OperationTree userStagingTree;
        OperationTree homeOperationTree;
        OperationTree homeLocalOperationTree;
        OperationTree homeStagingTree;
        PartialOperationStore retrievalTree;
        PartialOperationStore homeRetrievalTree;
        final Map<SyncUnitId, Map<String, Long>> maxOperationClocks = new HashMap<>();
        /** The direct messages this user sent that reached their recipient. */
        OperationIndex deliveredMessages;
        /** The direct messages this user received. */
        UserInbox inbox;
        ActiveNodeSet activeNodeSet = new ActiveNodeSet();
        byte[] rootDirectoryGuid;
        byte[] snapshotState;
        UserFileTree fileSystem;
        ContactList contacts;
        long clock;
        long entityCounter;
        SyncUnitId homeSyncUnitId;
        final Map<String, String> sharedFolderLabels = new TreeMap<>();
        long nextNodeId;
        long persistedFileTreeRootOffset = -1;
        long persistedSnapshotRootOffset = -1;
        GuidMapper guidMapper;

        public UserId userId() {
            return UserId.fromPublicKey(userKey.publicKey());
        }

        public SyncUnitId syncUnitId() {
            return SyncUnitId.forUser(userId());
        }

        SyncUnitId fileUnitId() {
            return homeSyncUnitId == null ? syncUnitId() : homeSyncUnitId;
        }

        record OperationLog(OperationTree accepted, OperationTree local, OperationTree staging) {
            CombinedOperationTree all() {
                return new CombinedOperationTree(accepted, local, staging);
            }
        }

        OperationLog operationLog(SyncUnitId unitId) {
            if (unitId.equals(syncUnitId()))
                return new OperationLog(userOperationTree, userLocalOperationTree, userStagingTree);
            if (homeSyncUnitId != null && unitId.equals(homeSyncUnitId))
                return new OperationLog(homeOperationTree, homeLocalOperationTree, homeStagingTree);
            throw new IllegalArgumentException("Unknown user operation SyncUnit " + unitId);
        }

        Set<SyncUnitId> operationUnitIds() {
            var result = new java.util.LinkedHashSet<SyncUnitId>();
            result.add(syncUnitId());
            if (homeSyncUnitId != null)
                result.add(homeSyncUnitId);
            return result;
        }

        Set<String> operationSources(SyncUnitId unitId) {
            return operationLog(unitId).all().keySet().stream().map(id -> id.nodeKey).collect(Collectors.toSet());
        }

        Map<String, Long> maxOperationClock(SyncUnitId unitId) {
            return maxOperationClocks.computeIfAbsent(unitId, ignored -> new HashMap<>());
        }

        long maxKnownOperationClock(String source) {
            return maxOperationClocks.values().stream()
                    .mapToLong(clocks -> clocks.getOrDefault(source, 0L))
                    .max().orElse(0L);
        }

        int retrievalCount() {
            return (retrievalTree == null ? 0 : retrievalTree.size())
                    + (homeRetrievalTree == null ? 0 : homeRetrievalTree.size());
        }

        PartialOperationStore retrievalTree(SyncUnitId unitId) {
            if (unitId.equals(syncUnitId()))
                return retrievalTree;
            if (homeSyncUnitId != null && unitId.equals(homeSyncUnitId))
                return homeRetrievalTree;
            throw new IllegalArgumentException("Unknown user operation SyncUnit " + unitId);
        }

        /**
         * The operation currently being received from the given source node (hex
         * node key), or null.
         */
        PartialOperationStore.Partial retrievalProgress(SyncUnitId unitId, String source) {
            var slot = PartialOperationStore.sourceSlot(source);
            return slot == null ? null : retrievalTree(unitId).get(slot);
        }

        Transfer serveOne(SyncUnitId unitId, Map<String, Long> fromClock, Map<String, Integer> offsets,
                int byteBudget) {
            var operations = operationLog(unitId).all();
            for (var source : new TreeSet<>(fromClock.keySet())) {
                long clock = fromClock.get(source);
                boolean first = true;
                for (var operation : operations.values()) {
                    if (!operation.id.nodeKey.equals(source) || operation.id.clock <= clock)
                        continue;
                    int offset = first ? offsets.getOrDefault(source, 0) : 0;
                    first = false;
                    if (offset > operation.payload.length)
                        throw new IllegalArgumentException("Invalid operation transfer offset");
                    int count = Math.min(operation.payload.length - offset, byteBudget);
                    boolean complete = offset + count == operation.payload.length;
                    if (count == 0 && !complete)
                        return null;
                    return new Transfer(unitId, operation.id, operation.payload.length, offset,
                            Arrays.copyOfRange(operation.payload, offset, offset + count), operation.signature,
                            complete);
                }
            }
            return null;
        }

        void receive(Transfer transfer, Node node) {
            if (transfer.totalLength < 0 || transfer.offset < 0
                    || transfer.offset + transfer.bytes.length > transfer.totalLength)
                throw new IllegalArgumentException("Invalid operation transfer");
            String source = transfer.id.nodeKey;
            var receiving = retrievalTree(transfer.syncUnitId);
            var slot = PartialOperationStore.sourceSlot(transfer.id.nodeId);
            var partial = receiving.get(slot);
            if (transfer.complete) {
                byte[] payload;
                byte[] signature;
                if (transfer.offset == 0) {
                    payload = transfer.bytes;
                    signature = transfer.signature;
                } else {
                    if (partial == null || !partial.id().equals(transfer.id)
                            || partial.totalLength() != transfer.totalLength
                            || partial.receivedLength() != transfer.offset
                            || !Arrays.equals(partial.signature(), transfer.signature))
                        throw new IllegalArgumentException("Operation transfer does not continue partial data");
                    payload = receiving.assemble(slot, transfer.bytes);
                    signature = partial.signature();
                }
                if (payload.length != transfer.totalLength)
                    throw new IllegalArgumentException("Incomplete operation marked complete");
                if (!verifyOperationSignature(userKey.publicKey(), transfer.id, payload, signature))
                    throw new IllegalArgumentException("Invalid user operation signature");
                requireUserUnitModification(userKey.publicKey());
                if (!node.unitIdForOperation(this, payload).equals(transfer.syncUnitId))
                    throw new IllegalArgumentException("Operation does not belong to its transfer SyncUnit");
                var log = operationLog(transfer.syncUnitId);
                if (log.staging.get(transfer.id) == null)
                    log.staging.put(transfer.id, new Operation(transfer.id, payload, signature));
                receiving.remove(slot);
                maxOperationClock(transfer.syncUnitId).merge(source, transfer.id.clock, Math::max);
                clock = Math.max(clock, transfer.id.clock);
                node.clock = Math.max(node.clock, transfer.id.clock);
                node.advanceUnitClock(this, payload, transfer.id.clock);
            } else {
                if (partial == null || !partial.id().equals(transfer.id)
                        || partial.totalLength() != transfer.totalLength) {
                    if (transfer.offset != 0)
                        throw new IllegalArgumentException("Missing initial operation transfer segment");
                    partial = receiving.begin(slot, transfer.id, transfer.totalLength, transfer.signature);
                }
                if (partial.receivedLength() != transfer.offset
                        || !Arrays.equals(partial.signature(), transfer.signature))
                    throw new IllegalArgumentException("Operation transfer segment is out of order");
                receiving.append(slot, transfer.bytes, 0, transfer.bytes.length);
            }
        }
    }

    public record UserStatus(UserId userId, String localName, int activeNodeCount,
            int pendingLocalOperationCount, int pendingIncomingOperationCount) {
    }

    public synchronized NodeUserHandle createNewUser() {

        var userKey = Ed25519PrivateKey.generateKeyPair();
        return createNewUser(userKey, defaultUserName(userKey));
    }

    public synchronized NodeUserHandle createNewUser(String localName) {
        return createNewUser(Ed25519PrivateKey.generateKeyPair(), localName);
    }

    private synchronized NodeUserHandle createNewUser(PrivKey userKey, String localName) {
        validateLocalName(localName);
        ensureNameAvailable(localName, null);
        var data = new NodeUserData();
        data.userKey = userKey;
        data.localName = localName;
        data.activeNodeSet.nodes.add(nodeId);
        data.activeNodeSet.setVersion(nodeId, nextClock());
        users.put(data.userId(), data);
        ensureUserSyncUnit(data);
        ensureHomeUnit(data);
        data.rootDirectoryGuid = nextEntityId(data, data.fileUnitId());
        data.guidMapper = new GuidMapper(dataStorage, unitRoots, data.fileUnitId(), 0);
        data.fileSystem = UserFileTree.empty(dataStorage, data.guidMapper, data.rootDirectoryGuid);
        data.contacts = ContactList.empty(data.userId());
        data.snapshotState = new UserState(data.fileSystem, data.contacts).serializeState();
        var handle = new NodeUserHandle(this, data);
        persistState();
        return handle;
    }

    public synchronized NodeUserHandle join(PrivKey userKey) {
        return join(userKey, defaultUserName(userKey));
    }

    public synchronized NodeUserHandle join(PrivKey userKey, String localName) {
        validateLocalName(localName);
        ensureNameAvailable(localName, null);
        var userId = UserId.fromPublicKey(userKey.publicKey());
        if (users.containsKey(userId))
            throw new IllegalArgumentException("User is already configured on this node");
        var peer = network.getPeersForUser(userId).stream().min(PeerId::compareTo)
                .orElseThrow(() -> new IllegalArgumentException("No node hosts user " + userId));
        var peerNode = network.nodes.get(peer);
        var peerData = peerNode.users.get(userId);
        clock = Math.max(clock, peerNode.clock);

        var data = new NodeUserData();
        data.userKey = userKey;
        data.localName = localName;
        data.rootDirectoryGuid = peerData.rootDirectoryGuid.clone();
        data.homeSyncUnitId = peerData.homeSyncUnitId;
        initializeUserOperationTrees(data);
        data.snapshotState = UserState.transferableSnapshot(peerNode.dataStorage, peerData.guidMapper, userId,
                peerData.snapshotState);
        for (var unitId : data.operationUnitIds()) {
            var localLog = data.operationLog(unitId);
            var peerLog = peerData.operationLog(unitId);
            for (var operation : peerLog.accepted().operations())
                localLog.accepted().put(operation.id, operation);
            for (var operation : peerLog.staging().operations())
                localLog.staging().put(operation.id, operation);
            for (var operation : peerLog.local().operations())
                localLog.staging().put(operation.id, operation);
            data.maxOperationClock(unitId).putAll(peerData.maxOperationClock(unitId));
        }
        data.clock = peerData.clock;
        data.activeNodeSet = peerData.activeNodeSet.copy();
        data.activeNodeSet.nodes.add(nodeId);
        data.activeNodeSet.setVersion(nodeId, nextClock());
        users.put(userId, data);
        ensureUserSyncUnit(data);
        ensureHomeUnit(data);
        data.guidMapper = new GuidMapper(dataStorage, unitRoots, data.fileUnitId(), 0);
        data.snapshotState = UserState.materializeSnapshot(dataStorage, data.guidMapper, userId,
                data.snapshotState);
        var state = UserState.replayFromState(dataStorage, data.guidMapper, data.snapshotState, userId,
                data.operationLog(data.fileUnitId()).all().values(),
                data.operationLog(data.syncUnitId()).all().values());
        data.fileSystem = state.fileSystem;
        data.contacts = state.contacts;
        var handle = new NodeUserHandle(this, data);
        handle.syncFrom(peer);
        peerData.activeNodeSet.nodes.add(nodeId);
        peerData.activeNodeSet.setVersion(peerNode.nodeId, peerNode.nextClock());
        peerNode.persistState();
        persistState();
        return handle;
    }

    public synchronized NodeUserHandle joinRemote(PrivKey userKey, String localName, PeerId remotePeerId,
            Multiaddr address) {
        addRemoteAddress(remotePeerId, address);
        return joinRemote(userKey, localName, remotePeerId);
    }

    public NodeUserHandle joinRemote(PrivKey userKey, String localName) {
        if (remoteHost == null)
            throw new IllegalStateException("Start remote networking before probing for a user");
        RuntimeException lastFailure = null;
        for (PeerId candidate : remotePeerCandidates()) {
            try {
                var response = exchangeRemote(candidate, signRemoteRequest(Sync.RemoteSyncRequestProto.newBuilder()
                        .setUserId(com.google.protobuf.ByteString.copyFrom(
                                UserId.fromPublicKey(userKey.publicKey()).bytes()))
                        .setRequesterUserPublicKey(
                                com.google.protobuf.ByteString.copyFrom(userKey.publicKey().bytes()))
                        .setIncludeHistory(true)
                        .setJoiningNodeId(nodeKey)
                        .build(), userKey));
                if (response.getUserFound())
                    return joinRemote(userKey, localName, candidate);
            } catch (RuntimeException error) {
                lastFailure = error;
            }
        }
        var error = new IllegalArgumentException("No known peer hosts this user");
        if (lastFailure != null)
            error.addSuppressed(lastFailure);
        throw error;
    }

    public NodeUserHandle joinRemote(PrivKey userKey, String localName, PeerId remotePeerId) {
        NodeUserHandle handle;
        synchronized (this) {
            validateLocalName(localName);
            ensureNameAvailable(localName, null);
            if (users.containsKey(UserId.fromPublicKey(userKey.publicKey())))
                throw new IllegalArgumentException("User is already configured on this node");
        }
        addRemotePeer(remotePeerId);
        var response = exchangeRemote(remotePeerId, signRemoteRequest(Sync.RemoteSyncRequestProto.newBuilder()
                .setUserId(com.google.protobuf.ByteString.copyFrom(
                        UserId.fromPublicKey(userKey.publicKey()).bytes()))
                .setRequesterUserPublicKey(
                        com.google.protobuf.ByteString.copyFrom(userKey.publicKey().bytes()))
                .setIncludeHistory(true)
                .setJoiningNodeId(nodeKey)
                .build(), userKey));
        synchronized (this) {
            if (!response.getUserFound())
                throw new IllegalArgumentException("Remote peer does not host this user");
            clock = Math.max(clock, response.getNodeClock());

            var data = new NodeUserData();
            data.userKey = userKey;
            data.localName = localName;
            data.snapshotState = UserState.snapshotWithFileTree(response.getContactsList(),
                    response.getFileTreeRootId().toByteArray(), response.getFileTreeStatus(),
                    response.getFileTreeEntriesList());
            if (response.getFileTreeRootId().isEmpty())
                throw new IllegalArgumentException("Remote user history has no file-tree root");
            data.rootDirectoryGuid = response.getFileTreeRootId().toByteArray();
            if (!response.getHomeSyncUnitId().isEmpty())
                data.homeSyncUnitId = SyncUnitId.fromBytes(response.getHomeSyncUnitId().toByteArray());
            initializeUserOperationTrees(data);
            for (var entry : response.getMaxOperationClockList()) {
                var unitId = SyncUnitId.fromBytes(entry.getSyncUnitId().toByteArray());
                data.maxOperationClock(unitId).put(entry.getNodeId(), 0L);
                data.clock = Math.max(data.clock, entry.getClock());
                clock = Math.max(clock, entry.getClock());
            }
            data.activeNodeSet.loadFrom(response.getActiveNodeSet());
            data.activeNodeSet.nodes.add(nodeId);
            data.activeNodeSet.setVersion(nodeId, nextClock());
            users.put(data.userId(), data);
            ensureUserSyncUnit(data);
            ensureHomeUnit(data);
            data.guidMapper = new GuidMapper(dataStorage, unitRoots, data.fileUnitId(), 0);
            data.snapshotState = UserState.materializeSnapshot(dataStorage, data.guidMapper, data.userId(),
                    data.snapshotState);
            var state = UserState.replayFromState(dataStorage, data.guidMapper, data.snapshotState,
                    data.userId(), data.operationLog(data.fileUnitId()).all().values(),
                    data.operationLog(data.syncUnitId()).all().values());
            data.fileSystem = state.fileSystem;
            data.contacts = state.contacts;
            persistState();
            handle = new NodeUserHandle(this, data);
        }
        while (response.getMaxOperationClockList().stream().anyMatch(entry -> {
            synchronized (this) {
                return handle.data.maxOperationClock(
                        SyncUnitId.fromBytes(entry.getSyncUnitId().toByteArray()))
                        .getOrDefault(entry.getNodeId(), 0L) < entry.getClock();
            }
        }))
            handle.syncFrom(remotePeerId);
        return handle;
    }

    public synchronized void renameUser(UserId userId, String localName) {
        validateLocalName(localName);
        var data = users.get(userId);
        if (data == null)
            throw new IllegalArgumentException("User is not configured on this node");
        ensureNameAvailable(localName, userId);
        data.localName = localName;
        persistState();
    }

    public synchronized void setSharedFolderLabel(UserId userId, SyncUnitId unitId, String label) {
        var user = requireConfiguredUser(userId);
        // fails unless the unit is a hosted shared folder
        syncUnits.sharedFolder(unitId);
        setSharedFolderLabel(user, unitId, label);
    }

    private void setSharedFolderLabel(NodeUserData user, SyncUnitId unitId, String label) {
        if (label == null || label.isBlank() || label.equals("home") || label.equals(".")
                || label.equals("..") || label.indexOf('/') >= 0
                || label.indexOf('\\') >= 0 || label.indexOf('\0') >= 0)
            throw new IllegalArgumentException("Invalid shared-folder label");
        var operation = Sync.UserOperationProto.newBuilder()
                .setKind(Sync.UserOperationProto.Kind.SET_SHARED_FOLDER_LABEL)
                .setSyncUnitId(com.google.protobuf.ByteString.copyFrom(unitId.bytes()))
                .setName(label)
                .build();
        recordLocalOperation(user, operation.toByteArray());
        user.sharedFolderLabels.put(unitId.toString(), label);
        persistState();
    }

    public record RootEntry(String label, SyncUnitId unitId, boolean home, boolean conflict) {
    }

    public synchronized List<RootEntry> listRootEntries(UserId userId) {
        var user = requireConfiguredUser(userId);
        var result = new java.util.ArrayList<RootEntry>();
        if (user.homeSyncUnitId != null)
            result.add(new RootEntry("home", user.homeSyncUnitId, true, false));
        var byLabel = new java.util.TreeMap<String, List<SyncUnitId>>();
        user.sharedFolderLabels.forEach((unitHex, label) -> {
            if (!user.participatingSyncUnitIds.contains(unitHex))
                return;
            byLabel.computeIfAbsent(label, ignored -> new java.util.ArrayList<>())
                    .add(SyncUnitId.fromBytes(HexFormat.of().parseHex(unitHex)));
        });
        for (var entry : byLabel.entrySet()) {
            entry.getValue().sort(java.util.Comparator.naturalOrder());
            result.add(new RootEntry(entry.getKey(), entry.getValue().get(0), false,
                    entry.getValue().size() > 1));
        }
        result.sort(java.util.Comparator.comparing(RootEntry::label));
        return List.copyOf(result);
    }

    public synchronized List<Sync.UserMessageProto> getInboxMessages(UserId userId) {
        return sortedInbox(requireConfiguredUser(userId)).stream().map(UserInbox.Message::message).toList();
    }

    /** The inbox ordered by message ID; the messages are read from the B-tree. */
    private static List<UserInbox.Message> sortedInbox(NodeUserData user) {
        var result = new java.util.ArrayList<UserInbox.Message>();
        user.inbox.messages().forEach(result::add);
        result.sort(Comparator.comparing(UserInbox.Message::messageId));
        return result;
    }

    /**
     * A direct message together with its direction and the Lamport clock of the
     * signed operation that created it. The clock gives the desktop UI a stable,
     * causal ordering for a user's conversation history.
     */
    public record UserMessageEntry(Sync.UserMessageProto message, boolean outgoing, long lamportClock) {
    }

    /**
     * Returns the complete local view of a user's direct messages: everything in
     * the inbox plus every message authored by the user, delivered or still
     * queued. This is what the chat and mail views need to show a full history,
     * unlike {@link #getOutboxMessages(PubKey)} which only contains pending items.
     */
    public synchronized List<UserMessageEntry> getUserMessageLog(UserId userId) {
        var user = requireConfiguredUser(userId);
        var result = new java.util.ArrayList<UserMessageEntry>();
        for (var stored : user.inbox.messages())
            result.add(new UserMessageEntry(stored.message(), false, stored.operationId().clock));
        for (var operation : user.operationLog(user.syncUnitId()).all().values()) {
            var message = parseOutgoingMessage(user.userId(), operation);
            if (message != null)
                result.add(new UserMessageEntry(message, true, operation.id.clock));
        }
        result.sort(Comparator.comparingLong(UserMessageEntry::lamportClock)
                .thenComparing(entry -> entry.message().getMessageId()));
        return List.copyOf(result);
    }

    public synchronized List<Sync.UserMessageProto> getOutboxMessages(UserId userId) {
        var user = requireConfiguredUser(userId);
        var result = new java.util.TreeMap<String, Sync.UserMessageProto>();
        for (var operation : user.operationLog(user.syncUnitId()).all().values()) {
            var message = parseOutgoingMessage(user.userId(), operation);
            if (message != null && !user.deliveredMessages.contains(message.getMessageId()))
                result.put(message.getMessageId(), message);
        }
        return List.copyOf(result.values());
    }

    void deliverPendingMessages() {
        var peersByRecipient = new HashMap<UserId, List<PeerId>>();
        for (var sender : userSnapshot()) {
            for (var operation : messageOperations(sender)) {
                var message = parseOutgoingMessage(sender.userId(), operation);
                if (message == null || isMessageDelivered(sender, message.getMessageId()))
                    continue;
                var recipientId = UserId.fromBytes(message.getRecipientUserId().toByteArray());
                for (var recipientNode : List.copyOf(network.nodes.values())) {
                    if (!recipientNode.hostsUser(recipientId)
                            || !recipientNode.storeIncomingMessage(operation, sender.userKey.publicKey(),
                                    sender.userId()))
                        continue;
                    markMessageDelivered(sender, message.getMessageId(), operation.id);
                    for (var recipientReplica : List.copyOf(network.nodes.values()))
                        if (recipientReplica.hostsUser(recipientId))
                            recipientReplica.copyInboxMessage(recipientNode, recipientId, message.getMessageId());
                    persistState();
                    break;
                }
                if (isMessageDelivered(sender, message.getMessageId()))
                    continue;
                var remotePeers = peersByRecipient.computeIfAbsent(recipientId, this::resolveRecipientPeers);
                for (var remotePeer : remotePeers) {
                    if (network.nodes.containsKey(remotePeer))
                        continue;
                    try {
                        var response = exchangeRemote(remotePeer, directMessageRequest(sender, operation));
                        if (!response.getDirectMessageStored())
                            continue;
                        markMessageDelivered(sender, message.getMessageId(), operation.id);
                        persistState();
                        break;
                    } catch (RuntimeException unavailablePeer) {
                        // Keep the message queued; the next sync retries delivery.
                    }
                }
            }
        }
    }

    private List<PeerId> resolveRecipientPeers(UserId recipientId) {
        var peers = new TreeSet<PeerId>(PeerId::compareTo);
        peers.addAll(network.getPeersForUser(recipientId));
        var candidates = new TreeSet<PeerId>(PeerId::compareTo);
        candidates.addAll(configuredRemotePeers());
        if (remoteHost != null)
            candidates.addAll(remoteHost.addressBook().getPeerIds());
        candidates.remove(peerId);
        for (var candidate : candidates) {
            if (network.nodes.containsKey(candidate))
                continue;
            try {
                var response = exchangeRemote(candidate, Sync.RemoteSyncRequestProto.newBuilder()
                        .setUserLookup(true)
                        .setUserId(com.google.protobuf.ByteString.copyFrom(recipientId.bytes()))
                        .build());
                if (response.getUserFound())
                    peers.add(candidate);
            } catch (RuntimeException unavailablePeer) {
                // An unreachable peer is retried on the next delivery round.
            }
        }
        return List.copyOf(peers);
    }

    private synchronized List<NodeUserData> userSnapshot() {
        return List.copyOf(users.values());
    }

    private synchronized java.util.Collection<Operation> messageOperations(NodeUserData sender) {
        return sender.operationLog(sender.syncUnitId()).all().values();
    }

    private synchronized boolean isMessageDelivered(NodeUserData sender, String messageId) {
        return sender.deliveredMessages.contains(messageId);
    }

    private synchronized void markMessageDelivered(NodeUserData sender, String messageId, OperationId operationId) {
        sender.deliveredMessages.put(messageId, operationId);
    }

    private static Sync.PersistedOperationProto persist(Operation operation) {
        return Sync.PersistedOperationProto.newBuilder()
                .setLamportClock(operation.id.clock)
                .setNodeId(com.google.protobuf.ByteString.copyFrom(operation.id.nodeId.bytes()))
                .setPayload(com.google.protobuf.ByteString.copyFrom(operation.payload))
                .setSignature(com.google.protobuf.ByteString.copyFrom(operation.signature))
                .build();
    }

    private synchronized Sync.RemoteSyncRequestProto directMessageRequest(NodeUserData sender, Operation operation) {
        var delivery = Sync.RemoteDirectMessageDeliveryProto.newBuilder()
                .setSenderUserId(com.google.protobuf.ByteString.copyFrom(sender.userId().bytes()))
                .setOperation(persist(operation));
        return signRemoteRequest(Sync.RemoteSyncRequestProto.newBuilder()
                .setDirectMessage(delivery)
                .setRequesterUserPublicKey(com.google.protobuf.ByteString.copyFrom(sender.userKey.publicKey().bytes()))
                .build(), sender.userKey);
    }

    private synchronized boolean storeIncomingMessage(Operation operation, PubKey senderPublicKey, UserId senderId) {
        if (!senderId.equals(UserId.fromPublicKey(senderPublicKey))
                || !verifyOperationSignature(senderPublicKey, operation.id, operation.payload, operation.signature))
            throw new IllegalArgumentException("Invalid direct message operation signature");
        Sync.UserOperationProto userOperation;
        Sync.UserMessageProto message;
        try {
            userOperation = Sync.UserOperationProto.parseFrom(operation.payload);
            if (userOperation.getKind() != Sync.UserOperationProto.Kind.DIRECT_MESSAGE)
                throw new IllegalArgumentException("Operation is not a direct message");
            message = Sync.UserMessageProto.parseFrom(userOperation.getMessagePayload());
        } catch (com.google.protobuf.InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("Invalid direct message payload", e);
        }
        var recipientId = UserId.fromBytes(userOperation.getRecipientUserId().toByteArray());
        if (!message.getMessageId().equals(userOperation.getMessageId())
                || !message.getSenderUserId().equals(com.google.protobuf.ByteString.copyFrom(senderId.bytes()))
                || !message.getRecipientUserId().equals(userOperation.getRecipientUserId()))
            throw new IllegalArgumentException("Direct message identity does not match its signed operation");
        var recipient = users.get(recipientId);
        if (recipient == null)
            return false;
        if (recipient.inbox.add(operation.id, operation.payload, operation.signature, senderPublicKey)) {
            var receipt = Sync.UserOperationProto.newBuilder()
                    .setKind(Sync.UserOperationProto.Kind.RECEIVE_MESSAGE)
                    .setMessageId(message.getMessageId())
                    .setRecipientUserId(com.google.protobuf.ByteString.copyFrom(recipientId.bytes()))
                    .setMessagePayload(userOperation.getMessagePayload())
                    .setOriginalOperationPayload(com.google.protobuf.ByteString.copyFrom(operation.payload))
                    .setOriginalOperationSignature(com.google.protobuf.ByteString.copyFrom(operation.signature))
                    .setOriginalOperationLamportClock(operation.id.clock)
                    .setOriginalOperationNodeId(com.google.protobuf.ByteString.copyFrom(operation.id.nodeId.bytes()))
                    .setOriginalOperationAuthorPublicKey(
                            com.google.protobuf.ByteString.copyFrom(senderPublicKey.bytes()))
                    .build();
            recordLocalOperation(recipient, receipt.toByteArray());
            new NodeUserHandle(this, recipient).rebuildCurrentState();
            rebuildInboxMessages(recipient);
        }
        persistState();
        return true;
    }

    synchronized void rebuildInboxMessages(NodeUserData user) {
        for (var operation : user.operationLog(user.syncUnitId()).all().values()) {
            Sync.UserOperationProto receipt;
            try {
                receipt = Sync.UserOperationProto.parseFrom(operation.payload);
            } catch (com.google.protobuf.InvalidProtocolBufferException e) {
                throw new IllegalArgumentException("Invalid user operation payload", e);
            }
            if (receipt.getKind() != Sync.UserOperationProto.Kind.RECEIVE_MESSAGE)
                continue;
            var senderOperationId = new OperationId(receipt.getOriginalOperationLamportClock(),
                    NodeId.fromBytes(receipt.getOriginalOperationNodeId().toByteArray()));
            byte[] senderOperationPayload = receipt.getOriginalOperationPayload().toByteArray();
            byte[] senderSignature = receipt.getOriginalOperationSignature().toByteArray();
            Sync.UserMessageProto receiptMessage;
            try {
                receiptMessage = Sync.UserMessageProto.parseFrom(receipt.getMessagePayload());
            } catch (com.google.protobuf.InvalidProtocolBufferException e) {
                throw new IllegalArgumentException("Invalid recipient message receipt", e);
            }
            var senderPublicKey = PubKey.from(receipt.getOriginalOperationAuthorPublicKey().toByteArray());
            var senderUserId = UserId.fromBytes(receiptMessage.getSenderUserId().toByteArray());
            if (!senderUserId.equals(UserId.fromPublicKey(senderPublicKey)))
                throw new IllegalArgumentException("Recipient receipt has an invalid sender identity");
            if (!verifyOperationSignature(senderPublicKey, senderOperationId, senderOperationPayload, senderSignature))
                throw new IllegalArgumentException("Recipient receipt has an invalid sender signature");
            var message = parseOutgoingMessage(senderUserId,
                    new Operation(senderOperationId, senderOperationPayload, senderSignature));
            if (message == null || !message.getMessageId().equals(receipt.getMessageId())
                    || !message.equals(receiptMessage)
                    || !message.getRecipientUserId()
                            .equals(com.google.protobuf.ByteString.copyFrom(user.userId().bytes()))
                    || !receipt.getRecipientUserId()
                            .equals(com.google.protobuf.ByteString.copyFrom(user.userId().bytes())))
                throw new IllegalArgumentException("Invalid recipient message receipt");
            user.inbox.add(senderOperationId, senderOperationPayload, senderSignature, senderPublicKey);
        }
    }

    /**
     * Copies a message another node of the same user stored into this node's
     * inbox. Replicas have no receipt operation for it, so it cannot be derived
     * from the operation log.
     */
    private void copyInboxMessage(Node source, UserId recipientId, String messageId) {
        UserInbox.Message message;
        synchronized (source) {
            var sourceUser = source.users.get(recipientId);
            message = sourceUser == null ? null : sourceUser.inbox.get(messageId);
        }
        if (message == null)
            return;
        synchronized (this) {
            var recipient = users.get(recipientId);
            if (recipient == null)
                return;
            recipient.inbox.add(message.operationId(), message.operationPayload(), message.signature(),
                    message.senderPublicKey());
            persistState();
        }
    }

    private static Sync.UserMessageProto parseOutgoingMessage(UserId senderId, Operation operation) {
        try {
            var userOperation = Sync.UserOperationProto.parseFrom(operation.payload);
            if (userOperation.getKind() != Sync.UserOperationProto.Kind.DIRECT_MESSAGE)
                return null;
            var message = Sync.UserMessageProto.parseFrom(userOperation.getMessagePayload());
            if (message.getType() == Sync.UserMessageProto.Type.UNRECOGNIZED)
                throw new IllegalArgumentException("Unknown user message type");
            boolean invitation = message.getType() == Sync.UserMessageProto.Type.SHARED_FOLDER_INVITATION
                    || message.getType() == Sync.UserMessageProto.Type.MESSAGE_CHANNEL_INVITATION
                    || message.getType() == Sync.UserMessageProto.Type.TODO_LIST_INVITATION;
            if (userOperation.getMessageId().isBlank()
                    || !message.getMessageId().equals(userOperation.getMessageId())
                    || !message.getSenderUserId().equals(com.google.protobuf.ByteString.copyFrom(senderId.bytes()))
                    || !message.getRecipientUserId().equals(userOperation.getRecipientUserId())
                    || invitation != (message.getInvitedSyncUnitId().size() == SyncUnitId.LENGTH))
                throw new IllegalArgumentException("Direct message identity does not match its operation");
            return message;
        } catch (com.google.protobuf.InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("Invalid direct message operation", e);
        }
    }

    NodeUserData requireConfiguredUser(UserId userId) {
        var user = users.get(userId);
        if (user == null)
            throw new IllegalArgumentException("User is not configured on this node");
        return user;
    }

    private void ensureHomeUnit(NodeUserData user) {
        if (user.homeSyncUnitId == null)
            user.homeSyncUnitId = syncUnits.newUnitId();
        syncUnits.ensureHomeUnit(user);
        user.participatingSyncUnitIds.add(user.homeSyncUnitId.toString());
        initializeUserOperationTrees(user);
    }

    private void initializeUserOperationTrees(NodeUserData user) {
        var userUnit = user.syncUnitId();
        if (user.userOperationTree == null) {
            user.userOperationTree = new OperationTree(dataStorage, unitRoots.get(userUnit,
                    UnitRootStore.ACCEPTED_OPERATIONS));
            user.userLocalOperationTree = new OperationTree(dataStorage, unitRoots.get(userUnit,
                    UnitRootStore.LOCAL_OPERATIONS));
            user.userStagingTree = new OperationTree(dataStorage, unitRoots.get(userUnit,
                    UnitRootStore.STAGING_OPERATIONS));
        }
        if (user.retrievalTree == null)
            user.retrievalTree = new PartialOperationStore(dataStorage,
                    unitRoots.get(userUnit, UnitRootStore.PARTIAL_OPERATIONS));
        if (user.inbox == null)
            user.inbox = new UserInbox(dataStorage, user.userId(), unitRoots.get(userUnit, UnitRootStore.INBOX));
        if (user.deliveredMessages == null)
            user.deliveredMessages = new OperationIndex(dataStorage,
                    unitRoots.get(userUnit, UnitRootStore.DELIVERED_MESSAGES));
        if (user.homeSyncUnitId != null && user.homeOperationTree == null) {
            var homeUnit = user.homeSyncUnitId;
            user.homeOperationTree = new OperationTree(dataStorage, unitRoots.get(homeUnit,
                    UnitRootStore.ACCEPTED_OPERATIONS));
            user.homeLocalOperationTree = new OperationTree(dataStorage, unitRoots.get(homeUnit,
                    UnitRootStore.LOCAL_OPERATIONS));
            user.homeStagingTree = new OperationTree(dataStorage, unitRoots.get(homeUnit,
                    UnitRootStore.STAGING_OPERATIONS));
        }
        if (user.homeSyncUnitId != null && user.homeRetrievalTree == null)
            user.homeRetrievalTree = new PartialOperationStore(dataStorage,
                    unitRoots.get(user.homeSyncUnitId, UnitRootStore.PARTIAL_OPERATIONS));
    }

    private void ensureUserSyncUnit(NodeUserData user) {
        syncUnits.ensureUserUnit(user);
        user.participatingSyncUnitIds.add(user.syncUnitId().toString());
        initializeUserOperationTrees(user);
        applyParticipationOperations(user);
    }

    /**
     * Mirrors a locally started leave process into the home unit, which keeps its
     * own active-node set. User synchronization carries the home membership.
     */
    synchronized void mirrorStartLeaving(NodeUserData user, NodeId leavingNodeId, String processId) {
        if (user.homeSyncUnitId == null)
            return;
        var home = syncUnits.find(user.homeSyncUnitId);
        if (home == null || home.activeNodeSet() == user.activeNodeSet)
            return;
        if (home.activeNodeSet().startLeaving(leavingNodeId, processId,
                user.maxOperationClock(user.homeSyncUnitId), nodeId, home::tick))
            clock = Math.max(clock, home.clock());
    }

    /**
     * Applies a user active-node-set exchange to the separately tracked home unit.
     */
    synchronized void syncHomeActiveNodeSet(NodeUserData user, ActiveNodeSet remote, NodeId senderNodeId) {
        if (user.homeSyncUnitId == null)
            return;
        var home = syncUnits.find(user.homeSyncUnitId);
        if (home == null || home.activeNodeSet() == user.activeNodeSet)
            return;
        home.activeNodeSet().mergeFrom(remote, nodeId, senderNodeId, home::tick);
        home.activeNodeSet().updateLeaving(nodeId, user.maxOperationClock(user.homeSyncUnitId), home::tick);
        clock = Math.max(clock, home.clock());
    }


    synchronized void applyParticipationOperations(NodeUserData user) {
        for (var operation : user.operationLog(user.syncUnitId()).all().values()) {
            try {
                var userOperation = Sync.UserOperationProto.parseFrom(operation.payload);
                if (userOperation.getKind() == Sync.UserOperationProto.Kind.SET_SHARED_FOLDER_LABEL) {
                    var unitIdBytes = userOperation.getSyncUnitId().toByteArray();
                    if (unitIdBytes.length != SyncUnitId.LENGTH || userOperation.getName().isBlank())
                        throw new IllegalArgumentException("Invalid shared-folder label operation");
                    var label = userOperation.getName();
                    if (label.equals("home"))
                        throw new IllegalArgumentException("The label 'home' is reserved");
                    user.sharedFolderLabels.put(SyncUnitId.fromBytes(unitIdBytes).toString(), label);
                    continue;
                }
                if (userOperation.getKind() != Sync.UserOperationProto.Kind.PARTICIPATE_SYNC_UNIT
                        && userOperation.getKind() != Sync.UserOperationProto.Kind.LEAVE_SYNC_UNIT)
                    continue;
                var unitIdBytes = userOperation.getSyncUnitId().toByteArray();
                if (unitIdBytes.length != SyncUnitId.LENGTH)
                    throw new IllegalArgumentException("Invalid SyncUnit participation operation");
                var unitId = SyncUnitId.fromBytes(unitIdBytes).toString();
                if (userOperation.getKind() == Sync.UserOperationProto.Kind.PARTICIPATE_SYNC_UNIT)
                    user.participatingSyncUnitIds.add(unitId);
                else
                    user.participatingSyncUnitIds.remove(unitId);
            } catch (com.google.protobuf.InvalidProtocolBufferException e) {
                throw new IllegalArgumentException("Invalid user operation payload", e);
            }
        }
        user.participatingSyncUnitIds.add(user.syncUnitId().toString());
    }

    void recordSyncUnitParticipation(NodeUserData user, SyncUnitId id, boolean participating) {
        var operation = Sync.UserOperationProto.newBuilder()
                .setKind(participating ? Sync.UserOperationProto.Kind.PARTICIPATE_SYNC_UNIT
                        : Sync.UserOperationProto.Kind.LEAVE_SYNC_UNIT)
                .setSyncUnitId(com.google.protobuf.ByteString.copyFrom(id.bytes()))
                .build();
        recordLocalOperation(user, operation.toByteArray());
        if (participating)
            user.participatingSyncUnitIds.add(id.toString());
        else
            user.participatingSyncUnitIds.remove(id.toString());
    }

    public synchronized NodeUserHandle getUserByName(String localName) {
        return users.values().stream().filter(user -> user.localName.equals(localName)).findFirst()
                .map(user -> new NodeUserHandle(this, user))
                .orElseThrow(() -> new IllegalArgumentException("Unknown local user name: " + localName));
    }

    public synchronized NodeUserHandle getUser(UserId userId) {
        return new NodeUserHandle(this, requireConfiguredUser(userId));
    }

    public void exportUserKey(UserId userId, Path credentialFile, char[] password) {
        PrivKey userKey;
        synchronized (this) {
            var user = users.get(userId);
            if (user == null)
                throw new IllegalArgumentException("User is not configured on this node");
            userKey = user.userKey;
        }
        try {
            Files.write(credentialFile, createUserCredential(userKey, password).toByteArray());
            try {
                Files.setPosixFilePermissions(credentialFile, java.util.EnumSet.of(
                        java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                        java.nio.file.attribute.PosixFilePermission.OWNER_WRITE));
            } catch (UnsupportedOperationException ignored) {
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public String exportUserKeyToClipboard(UserId userId, char[] password) {
        PrivKey userKey;
        synchronized (this) {
            var user = users.get(userId);
            if (user == null)
                throw new IllegalArgumentException("User is not configured on this node");
            userKey = user.userKey;
        }
        return USER_KEY_CLIPBOARD_PREFIX + java.util.Base64.getEncoder()
                .encodeToString(createUserCredential(userKey, password).toByteArray());
    }

    private static Sync.UserCredentialProto createUserCredential(PrivKey userKey, char[] password) {
        try (var protection = new CredentialProtection(password)) {
            var credential = protection.encrypt(userKey.bytes());
            return Sync.UserCredentialProto.newBuilder()
                    .setCiphertext(com.google.protobuf.ByteString.copyFrom(credential.ciphertext()))
                    .setSalt(com.google.protobuf.ByteString.copyFrom(credential.salt()))
                    .setIv(com.google.protobuf.ByteString.copyFrom(credential.iv()))
                    .build();
        }
    }

    public static PrivKey importUserKey(Path credentialFile, char[] password) {
        try {
            return importUserCredential(Files.readAllBytes(credentialFile), password);
        } catch (com.google.protobuf.InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("Invalid user credential file", e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static PrivKey importUserKeyFromClipboard(String clipboardText, char[] password) {
        if (clipboardText == null || !clipboardText.startsWith(USER_KEY_CLIPBOARD_PREFIX))
            throw new IllegalArgumentException("Clipboard does not contain a p2p-sync user credential");
        try {
            byte[] credential = java.util.Base64.getDecoder()
                    .decode(clipboardText.substring(USER_KEY_CLIPBOARD_PREFIX.length()).trim());
            return importUserCredential(credential, password);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid p2p-sync clipboard credential", e);
        } catch (com.google.protobuf.InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("Invalid p2p-sync clipboard credential", e);
        }
    }

    private static PrivKey importUserCredential(byte[] bytes, char[] password)
            throws com.google.protobuf.InvalidProtocolBufferException {
        var credential = Sync.UserCredentialProto.parseFrom(bytes);
        try (var protection = new CredentialProtection(password)) {
            byte[] key = protection.decrypt(new CredentialProtection.EncryptedCredential(
                    credential.getCiphertext().toByteArray(),
                    credential.getSalt().toByteArray(),
                    credential.getIv().toByteArray()));
            return com.github.ruediste.p2psync.libp2p.crypto.Marshaling.unmarshalPrivateKey(key);
        }
    }

    public synchronized List<UserStatus> listUsers() {
        return users.values().stream()
                .map(user -> {
                    var log = user.operationLog(user.syncUnitId());
                    int localOperationCount = user.operationUnitIds().stream()
                            .map(user::operationLog)
                            .mapToInt(unitLog -> unitLog.local().size())
                            .sum();
                    return new UserStatus(user.userId(), user.localName, user.activeNodeSet.nodes.size(),
                            localOperationCount,
                            log.staging().size() + user.retrievalCount());
                })
                .sorted(Comparator.comparing(UserStatus::localName))
                .toList();
    }

    public void syncKnownPeers() {
        record UserPeerSync(NodeUserData user, PeerId peerId) {
        }
        var peers = new TreeSet<PeerId>(PeerId::compareTo);
        peers.addAll(network.nodes.keySet());
        peers.addAll(configuredRemotePeers());
        if (remoteHost != null)
            peers.addAll(remoteHost.addressBook().getPeerIds());
        peers.remove(peerId);

        var userWork = new java.util.ArrayList<UserPeerSync>();
        List<SyncUnitRegistry.PeerSync> unitWork;
        synchronized (this) {
            for (var user : users.values()) {
                for (PeerId remotePeerId : peers) {
                    if (user.activeNodeSet.nodes.contains(nodeIdFor(remotePeerId)))
                        userWork.add(new UserPeerSync(user, remotePeerId));
                }
            }
            unitWork = syncUnits.planPeerSync(peers);
        }

        for (var work : userWork) {
            Node localPeer = network.nodes.get(work.peerId());
            if (localPeer != null && !localPeer.hostsUser(work.user().userId()))
                continue;
            new NodeUserHandle(this, work.user()).syncFrom(work.peerId());
        }
        for (var work : unitWork)
            syncUnits.runPeerSync(work);
        deliverPendingMessages();
    }

    private void ensureNameAvailable(String localName, UserId exceptUser) {
        boolean used = users.values().stream()
                .anyMatch(user -> !user.userId().equals(exceptUser) && user.localName.equals(localName));
        if (used)
            throw new IllegalArgumentException("Local user name is already in use: " + localName);
    }

    private static void validateLocalName(String localName) {
        if (localName == null || localName.isBlank() || localName.equals(".") || localName.equals("..")
                || localName.indexOf('/') >= 0 || localName.indexOf('\0') >= 0)
            throw new IllegalArgumentException("Invalid local user name");
    }

    private static String defaultUserName(PrivKey userKey) {
        byte[] digest = CryptoUtils.sha256(userKey.publicKey().toProto().toByteArray());
        return "user-" + HexFormat.of().formatHex(digest, 0, 4);
    }

    synchronized void recordLocalOperation(NodeUserData data, byte[] payload) {
        requireUserUnitModification(data.userKey.publicKey());
        var unitId = unitIdForOperation(data, payload);
        var unit = syncUnits.find(unitId);
        long next = Math.max(data.clock, unit == null ? 0L : unit.clock()) + 1;
        data.clock = next;
        if (unit != null)
            unit.advanceClock(next);
        clock = Math.max(clock, data.clock);
        var id = new OperationId(next, nodeId);
        byte[] signature = data.userKey.sign(operationSigningBytes(id, payload));
        var operationLog = data.operationLog(unitId);
        operationLog.local().put(id, new Operation(id, payload, signature));
        data.maxOperationClock(unitId).put(nodeKey, id.clock);
        persistState();
    }

    /**
     * Returns the ID of the SyncUnit that owns an operation: file-tree operations
     * belong to the user's home unit, all other user operations to the USER unit.
     */
    SyncUnitId unitIdForOperation(NodeUserData user, byte[] payload) {
        boolean fileOperation;
        try {
            fileOperation = switch (Sync.UserOperationProto.parseFrom(payload).getKind()) {
                case SET_STATUS, CREATE_DIRECTORY, CREATE_FILE, WRITE_FILE, TRUNCATE_FILE, MOVE, RENAME,
                        DELETE ->
                    true;
                default -> false;
            };
        } catch (com.google.protobuf.InvalidProtocolBufferException e) {
            fileOperation = false;
        }
        return fileOperation ? user.fileUnitId() : user.syncUnitId();
    }

    /** Advances the owning unit's Lamport clock after receiving an operation. */
    synchronized void advanceUnitClock(NodeUserData user, byte[] payload, long operationClock) {
        var unit = syncUnits.find(unitIdForOperation(user, payload));
        if (unit == null)
            return;
        unit.advanceClock(operationClock);
        clock = Math.max(clock, unit.clock());
    }

    private static void requireUserUnitModification(PubKey author) {
        SyncUnitAuthorization.requireAuthorized(SyncUnitAuthorization.Type.USER, UserId.fromPublicKey(author), Map.of(),
                author,
                SyncUnitAuthorization.Action.MODIFY);
    }

    private static byte[] operationSigningBytes(OperationId id, byte[] payload) {
        return ByteBuffer.allocate(Long.BYTES + NodeId.LENGTH + payload.length)
                .putLong(id.clock).put(id.nodeId.bytes()).put(payload).array();
    }

    private static boolean verifyOperationSignature(PubKey author, OperationId id, byte[] payload,
            byte[] signature) {
        try {
            return author.verify(operationSigningBytes(id, payload), signature);
        } catch (RuntimeException invalidSignature) {
            return false;
        }
    }

    synchronized byte[] nextEntityId(NodeUserData user) {
        return nextEntityId(user, user.syncUnitId());
    }

    synchronized byte[] nextEntityId(NodeUserData user, SyncUnitId unitId) {
        var unit = syncUnits.find(unitId);
        if (unit == null)
            throw new IllegalArgumentException("Unknown SyncUnit " + unitId);
        long counter = unit.nextEntityCounter();
        user.entityCounter = Math.max(user.entityCounter, counter);
        return ByteBuffer.allocate(NodeId.LENGTH + Long.BYTES)
                .put(nodeId.bytes()).putLong(counter).array();
    }

    synchronized long nextClock() {
        return ++clock;
    }

    /** Raises the node clock to at least {@code atLeast}. */
    synchronized void observeClock(long atLeast) {
        clock = Math.max(clock, atLeast);
    }

    NodeId nodeId() {
        return nodeId;
    }

    String nodeKey() {
        return nodeKey;
    }

    NodeId nodeIdFor(PeerId peerId) {
        Node inMemoryPeer = network.nodes.get(peerId);
        if (inMemoryPeer != null)
            return inMemoryPeer.nodeId;
        if (remoteHost != null) {
            return remoteHost.network().connections().stream()
                    .filter(connection -> connection.secureSession().getRemoteId().equals(peerId))
                    .map(connection -> NodeId.fromPublicKey(connection.secureSession().getRemotePubKey()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("No authenticated NodeId for peer " + peerId));
        }
        throw new IllegalArgumentException("No authenticated NodeId for peer " + peerId);
    }

    String nodeKeyFor(PeerId peerId) {
        return nodeIdFor(peerId).hex();
    }

    /** Parses a 32-byte NodeId encoded as hex. */
    static byte[] parseNodeKey(String nodeKey) {
        if (nodeKey == null || nodeKey.length() != 2 * 32)
            throw new IllegalArgumentException("Invalid node key length");
        return HexFormat.of().parseHex(nodeKey);
    }

    static Sync.RemoteSyncRequestProto signRemoteRequest(Sync.RemoteSyncRequestProto request, PrivKey key) {
        var unsigned = request.toBuilder().clearRequesterSignature().build();
        var signature = key.sign(unsigned.toByteArray());
        return unsigned.toBuilder()
                .setRequesterSignature(com.google.protobuf.ByteString.copyFrom(signature))
                .build();
    }

    static boolean hasValidRequesterSignature(Sync.RemoteSyncRequestProto request, PubKey requester) {
        if (request.getRequesterSignature().isEmpty())
            return false;
        try {
            var unsigned = request.toBuilder().clearRequesterSignature().build();
            return requester.verify(unsigned.toByteArray(), request.getRequesterSignature().toByteArray());
        } catch (RuntimeException invalidSignature) {
            return false;
        }
    }

    private void persistUserFileTrees() {
        for (var user : users.values()) {
            if (user.guidMapper == null)
                user.guidMapper = new GuidMapper(dataStorage, unitRoots, user.fileUnitId(), user.nextNodeId);
            long fileTreeRoot = user.fileSystem.rootOffset();
            if (fileTreeRoot != user.persistedFileTreeRootOffset) {
                unitRoots.put(user.fileUnitId(), UnitRootStore.FILE_TREE, fileTreeRoot);
                user.persistedFileTreeRootOffset = fileTreeRoot;
            }
            long snapshotRoot = UserState.snapshotRootOffset(user.snapshotState);
            if (snapshotRoot != user.persistedSnapshotRootOffset) {
                unitRoots.put(user.fileUnitId(), UnitRootStore.SNAPSHOT_FILE_TREE, snapshotRoot);
                user.persistedSnapshotRootOffset = snapshotRoot;
            }
            user.nextNodeId = user.guidMapper.nextNodeId();
            user.guidMapper.flush();
        }
    }

    private static Sync.UserOperationProto parseUserOperation(Operation operation) {
        try {
            return Sync.UserOperationProto.parseFrom(operation.payload);
        } catch (com.google.protobuf.InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("Invalid user operation payload", e);
        }
    }

    private void persistUserOperationTrees() {
        for (var user : users.values()) {
            initializeUserOperationTrees(user);
            unitRoots.put(user.syncUnitId(), UnitRootStore.ACCEPTED_OPERATIONS,
                    user.userOperationTree.rootOffset());
            unitRoots.put(user.syncUnitId(), UnitRootStore.LOCAL_OPERATIONS,
                    user.userLocalOperationTree.rootOffset());
            unitRoots.put(user.syncUnitId(), UnitRootStore.STAGING_OPERATIONS,
                    user.userStagingTree.rootOffset());
            unitRoots.put(user.syncUnitId(), UnitRootStore.PARTIAL_OPERATIONS,
                    user.retrievalTree.rootOffset());
            unitRoots.put(user.syncUnitId(), UnitRootStore.INBOX, user.inbox.rootOffset());
            unitRoots.put(user.syncUnitId(), UnitRootStore.DELIVERED_MESSAGES,
                    user.deliveredMessages.rootOffset());
            if (user.homeSyncUnitId != null) {
                unitRoots.put(user.homeSyncUnitId, UnitRootStore.ACCEPTED_OPERATIONS,
                        user.homeOperationTree.rootOffset());
                unitRoots.put(user.homeSyncUnitId, UnitRootStore.LOCAL_OPERATIONS,
                        user.homeLocalOperationTree.rootOffset());
                unitRoots.put(user.homeSyncUnitId, UnitRootStore.STAGING_OPERATIONS,
                        user.homeStagingTree.rootOffset());
                unitRoots.put(user.homeSyncUnitId, UnitRootStore.PARTIAL_OPERATIONS,
                        user.homeRetrievalTree.rootOffset());
            }
        }
    }

    private void loadUserOperationTrees(NodeUserData user) {
        var unitId = user.syncUnitId();
        var author = user.userKey.publicKey();
        loadOperationTree(unitId, UnitRootStore.ACCEPTED_OPERATIONS, author, user.userOperationTree);
        loadOperationTree(unitId, UnitRootStore.LOCAL_OPERATIONS, author, user.userLocalOperationTree);
        loadOperationTree(unitId, UnitRootStore.STAGING_OPERATIONS, author, user.userStagingTree);
        if (user.homeSyncUnitId != null) {
            loadOperationTree(user.homeSyncUnitId, UnitRootStore.ACCEPTED_OPERATIONS, author,
                    user.homeOperationTree);
            loadOperationTree(user.homeSyncUnitId, UnitRootStore.LOCAL_OPERATIONS, author,
                    user.homeLocalOperationTree);
            loadOperationTree(user.homeSyncUnitId, UnitRootStore.STAGING_OPERATIONS, author,
                    user.homeStagingTree);
        }
    }

    private void loadOperationTree(SyncUnitId unitId, int kind, PubKey author, OperationTree target) {
        for (var operation : target.operations()) {
            if (!verifyOperationSignature(author, operation.id, operation.payload, operation.signature))
                throw new IllegalStateException("Persisted user operation has an invalid signature");
        }
    }

    synchronized void persistState() {
        if (restoringState)
            return;
        persistUserFileTrees();
        // The roots come first because the unit metadata reads the live state of the trees.
        syncUnits.registerRoots();
        var state = Sync.NodeStateProto.newBuilder()
                .setNodeId(com.google.protobuf.ByteString.copyFrom(nodeId.bytes()))
                .setPeerPrivateKey(com.google.protobuf.ByteString.copyFrom(peerPrivateKey.bytes()))
                .setClock(clock);
        for (var user : users.values()) {
            var storedUser = Sync.NodeUserStateProto.newBuilder()
                    .setUserPrivateKey(com.google.protobuf.ByteString.copyFrom(user.userKey.bytes()))
                    .setLocalName(user.localName)
                    .setRootDirectoryGuid(com.google.protobuf.ByteString.copyFrom(user.rootDirectoryGuid))
                    .setSnapshotState(com.google.protobuf.ByteString.copyFrom(user.snapshotState))
                    .setNextNodeId(user.nextNodeId)
                    .setClock(user.clock)
                    .setEntityCounter(user.entityCounter)
                    .setHomeSyncUnitId(user.homeSyncUnitId == null ? com.google.protobuf.ByteString.EMPTY
                            : com.google.protobuf.ByteString.copyFrom(user.homeSyncUnitId.bytes()));
            user.sharedFolderLabels.forEach((unitId, label) -> storedUser.addSharedFolderLabels(
                    Sync.SharedFolderLabelProto.newBuilder()
                            .setSyncUnitId(com.google.protobuf.ByteString.copyFrom(HexFormat.of().parseHex(unitId)))
                            .setLabel(label)));
            storedUser.setActiveNodeSet(user.activeNodeSet.toProto());
            user.maxOperationClocks.forEach((unitId, clocks) -> clocks.forEach((source, value) ->
                    storedUser.addMaxOperationClock(Sync.OperationClockProto.newBuilder()
                            .setSyncUnitId(com.google.protobuf.ByteString.copyFrom(unitId.bytes()))
                            .setNodeId(source).setClock(value))));
            user.participatingSyncUnitIds.forEach(id -> storedUser.addParticipatingSyncUnitIds(
                    com.google.protobuf.ByteString.copyFrom(HexFormat.of().parseHex(id))));
            state.addUsers(storedUser);
        }
        persistUserOperationTrees();
        syncUnits.addMetadata(state);
        storage.put(BlobStorage.NODE_STATE_ID, state.build());
        unitRoots.flush();
        storage.commit();
    }

    private void restoreState(Sync.NodeStateProto state) {
        network.nodes.remove(peerId, this);
        peerPrivateKey = com.github.ruediste.p2psync.libp2p.crypto.Marshaling
                .unmarshalPrivateKey(state.getPeerPrivateKey().toByteArray());
        peerId = PeerId.fromPubKey(peerPrivateKey.publicKey());
        nodeId = NodeId.fromPublicKey(peerPrivateKey.publicKey());
        if (!nodeId.equals(NodeId.fromBytes(state.getNodeId().toByteArray())))
            throw new IllegalStateException("Persisted node identity does not match its public key");
        nodeKey = nodeId.hex();
        clock = state.getClock();
        network.nodes.put(peerId, this);
        restoringState = true;
        boolean rebuiltFileTree = false;
        try {
            syncUnits.restore(state.getSyncUnitsList());
            for (var storedUser : state.getUsersList()) {
                var user = new NodeUserData();
                user.userKey = com.github.ruediste.p2psync.libp2p.crypto.Marshaling.unmarshalPrivateKey(
                        storedUser.getUserPrivateKey().toByteArray());
                user.localName = storedUser.getLocalName();
                user.rootDirectoryGuid = storedUser.getRootDirectoryGuid().toByteArray();
                user.snapshotState = storedUser.getSnapshotState().toByteArray();
                if (!storedUser.getHomeSyncUnitId().isEmpty())
                    user.homeSyncUnitId = SyncUnitId.fromBytes(storedUser.getHomeSyncUnitId().toByteArray());
                for (var label : storedUser.getSharedFolderLabelsList())
                    user.sharedFolderLabels.put(
                            SyncUnitId.fromBytes(label.getSyncUnitId().toByteArray()).toString(), label.getLabel());
                user.nextNodeId = storedUser.getNextNodeId();
                user.clock = storedUser.getClock();
                user.entityCounter = storedUser.getEntityCounter();
                for (var entry : storedUser.getMaxOperationClockList())
                    user.maxOperationClock(SyncUnitId.fromBytes(entry.getSyncUnitId().toByteArray()))
                            .put(entry.getNodeId(), entry.getClock());
                user.activeNodeSet.loadFrom(storedUser.getActiveNodeSet());
                for (var participatingId : storedUser.getParticipatingSyncUnitIdsList()) {
                    if (participatingId.size() != SyncUnitId.LENGTH)
                        throw new IllegalStateException("Invalid persisted SyncUnit ID");
                    user.participatingSyncUnitIds.add(SyncUnitId.fromBytes(participatingId.toByteArray()).toString());
                }
                user.contacts = UserState.contactsFromState(user.snapshotState, user.userId());
                users.put(user.userId(), user);
                ensureUserSyncUnit(user);
                ensureHomeUnit(user);
                user.guidMapper = new GuidMapper(dataStorage, unitRoots, user.fileUnitId(), user.nextNodeId);
                loadUserOperationTrees(user);
                long fileTreeRoot = unitRoots.get(user.fileUnitId(), UnitRootStore.FILE_TREE);
                if (fileTreeRoot != 0)
                    user.fileSystem = new UserFileTree(dataStorage, user.guidMapper,
                            user.rootDirectoryGuid, fileTreeRoot);
                else {
                    user.fileSystem = UserState.replayFromState(dataStorage, user.guidMapper,
                            user.snapshotState, user.userId(),
                            user.operationLog(user.fileUnitId()).all().values(),
                            user.operationLog(user.syncUnitId()).all().values()).fileSystem;
                    rebuiltFileTree = true;
                }
                rebuildInboxMessages(user);
                if (!user.operationLog(user.syncUnitId()).all().isEmpty()) {
                    var replayed = UserState.contactsFromState(user.snapshotState, user.userId());
                    for (var operation : user.operationLog(user.syncUnitId()).all().values())
                        replayed.apply(parseUserOperation(operation));
                    user.contacts = replayed;
                }
            }
        } finally {
            restoringState = false;
        }
        if (rebuiltFileTree)
            persistState();
    }

    @Override
    public synchronized void close() {
        persistState();
        if (remoteHost != null)
            remoteHost.stop().join();
        dataStorage.close();
        network.nodes.remove(peerId, this);
        if (temporaryDataFile != null) {
            try {
                Files.deleteIfExists(temporaryDataFile);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

}
