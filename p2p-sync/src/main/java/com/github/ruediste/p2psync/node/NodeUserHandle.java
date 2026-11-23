package com.github.ruediste.p2psync.node;

import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

import com.github.ruediste.p2psync.identity.NodeId;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.node.Node.NodeUserData;
import com.github.ruediste.p2psync.proto.Sync;
import com.github.ruediste.p2psync.util.FullGuid;

public class NodeUserHandle {
    private final Node node;
    public NodeUserData data;

    public Node getNode() {
        return node;
    }

    public NodeUserHandle(Node node, NodeUserData data) {
        this.node = node;
        this.data = data;
    }

    public void modify(Consumer<DataUserRoot> action) {
        synchronized (node) {
            var dataRoot = currentView();
            String previousStatus = dataRoot.userStatusMessage;
            byte[] previousRootId = dataRoot.rootDirectoryGuid.clone();
            var previousContacts = new java.util.ArrayList<>(dataRoot.contacts);
            action.accept(dataRoot);
            if (!java.util.Arrays.equals(previousRootId, dataRoot.rootDirectoryGuid))
                throw new IllegalArgumentException("The root directory identity is managed by the filesystem API");
            if (!java.util.Objects.equals(previousStatus, dataRoot.userStatusMessage)) {
                data.fileSystem.statusMessage = dataRoot.userStatusMessage;
                var operation = Sync.UserOperationProto.newBuilder()
                        .setKind(Sync.UserOperationProto.Kind.SET_STATUS)
                        .setStatusMessage(dataRoot.userStatusMessage)
                        .build();
                recordOperation(operation);
            }
            applyContactChanges(previousContacts, dataRoot.contacts);
        }
    }

    private void applyContactChanges(List<Contact> previous, List<Contact> updated) {
        var removed = new java.util.LinkedHashMap<String, Contact>();
        for (var contact : previous)
            removed.put(contact.contactId(), contact);
        var updatedById = new java.util.LinkedHashMap<String, Contact>();
        for (var contact : updated)
            updatedById.put(contact.contactId(), contact);

        for (var contactId : previous.stream().map(Contact::contactId)
                .filter(id -> !updatedById.containsKey(id)).toList()) {
            deleteContact(contactId);
            removed.remove(contactId);
        }
        for (var contact : updatedById.values()) {
            var old = removed.get(contact.contactId());
            if (old == null) {
                createContactWithId(contact.contactId(), contact.userId(), contact.firstName(), contact.lastName(),
                        contact.email(), contact.phone(), contact.notes());
            } else if (!old.equals(contact)) {
                updateContact(contact.contactId(), contact.userId(), contact.firstName(), contact.lastName(),
                        contact.email(), contact.phone(), contact.notes());
            }
        }
    }

    public <T> T read(Function<DataUserRoot, T> action) {
        synchronized (node) {
            return action.apply(currentView());
        }
    }

    private DataUserRoot currentView() {
        var result = new DataUserRoot();
        result.userStatusMessage = data.fileSystem.statusMessage;
        result.rootDirectoryGuid = data.rootDirectoryGuid.clone();
        result.contacts = data.contacts.list();
        return result;
    }

    public String sendMessage(UserId recipientUserId, Sync.UserMessageProto.Type type, String subject, String body,
            java.util.List<Sync.SyncUnitAttachmentProto> attachments, SyncUnitId invitedSyncUnitId) {
        String messageId;
        synchronized (node) {
            java.util.Objects.requireNonNull(recipientUserId);
            java.util.Objects.requireNonNull(type);
            if (type == Sync.UserMessageProto.Type.UNRECOGNIZED)
                throw new IllegalArgumentException("Unknown user message type");
            boolean invitation = type == Sync.UserMessageProto.Type.SHARED_FOLDER_INVITATION
                    || type == Sync.UserMessageProto.Type.MESSAGE_CHANNEL_INVITATION
                    || type == Sync.UserMessageProto.Type.TODO_LIST_INVITATION;
            if (invitation != (invitedSyncUnitId != null))
                throw new IllegalArgumentException("Invitation messages require exactly one SyncUnit ID");
            if (invitation) {
                var unit = node.syncUnits.get(invitedSyncUnitId);
                var expectedType = switch (type) {
                    case SHARED_FOLDER_INVITATION -> SyncUnitAuthorization.Type.SHARED_FOLDER;
                    case TODO_LIST_INVITATION -> SyncUnitAuthorization.Type.TODO_LIST;
                    case MESSAGE_CHANNEL_INVITATION -> SyncUnitAuthorization.Type.MESSAGE_CHANNEL;
                    default -> throw new IllegalArgumentException("Not a SyncUnit invitation message");
                };
                if (unit == null || unit.type != expectedType
                        || !unit.authorization.pendingInvitations().containsKey(recipientUserId))
                    throw new IllegalArgumentException(
                            "Invitation message requires a pending invitation for its recipient");
                SyncUnitAuthorization.requireAuthorized(unit.type, unit.creator, unit.authorization.members(),
                        data.userKey.publicKey(), SyncUnitAuthorization.Action.INVITE);
            }
            messageId = UUID.randomUUID().toString();
            var message = Sync.UserMessageProto.newBuilder()
                    .setMessageId(messageId)
                    .setSenderUserId(com.google.protobuf.ByteString.copyFrom(data.userId().bytes()))
                    .setRecipientUserId(com.google.protobuf.ByteString.copyFrom(recipientUserId.bytes()))
                    .setType(type)
                    .setSubject(subject == null ? "" : subject)
                    .setBody(body == null ? "" : body)
                    .addAllAttachments(attachments == null ? java.util.List.of() : attachments);
            if (invitedSyncUnitId != null)
                message.setInvitedSyncUnitId(com.google.protobuf.ByteString.copyFrom(invitedSyncUnitId.bytes()));
            recordOperation(Sync.UserOperationProto.newBuilder()
                    .setKind(Sync.UserOperationProto.Kind.DIRECT_MESSAGE)
                    .setMessageId(messageId)
                    .setRecipientUserId(com.google.protobuf.ByteString.copyFrom(recipientUserId.bytes()))
                    .setMessagePayload(message.build().toByteString())
                    .build());
        }
        node.deliverPendingMessages();
        return messageId;
    }

    public String sendChatMessage(UserId recipientUserId, String body,
            java.util.List<Sync.SyncUnitAttachmentProto> attachments) {
        return sendMessage(recipientUserId, Sync.UserMessageProto.Type.CHAT, "", body, attachments, null);
    }

    public String sendMailMessage(UserId recipientUserId, String subject, String body,
            java.util.List<Sync.SyncUnitAttachmentProto> attachments) {
        return sendMessage(recipientUserId, Sync.UserMessageProto.Type.MAIL, subject, body, attachments, null);
    }

    public void forEachSharedFile(SyncUnitId unitId, java.util.function.BiConsumer<String, Long> consumer) {
        node.forEachSharedFile(unitId, data.userId(), consumer);
    }

    public List<Node.SharedFileInfo> listSharedFileInfos(SyncUnitId unitId) {
        return node.listSharedFileInfos(unitId, data.userId());
    }

    public void setSharedFolderLabel(SyncUnitId unitId, String label) {
        node.setSharedFolderLabel(data.userId(), unitId, label);
    }

    public List<Node.RootEntry> listRoot() {
        return node.listRootEntries(data.userId());
    }

    public List<Contact> listContacts() {
        synchronized (node) {
            return data.contacts.list();
        }
    }

    public List<Contact> searchContacts(String query) {
        synchronized (node) {
            return data.contacts.search(query);
        }
    }

    public Optional<Contact> getContact(String contactId) {
        synchronized (node) {
            return data.contacts.get(contactId);
        }
    }

    public Optional<Contact> findContactByUserId(UserId userId) {
        synchronized (node) {
            Objects.requireNonNull(userId);
            return data.contacts.findByUserId(userId);
        }
    }

    public Contact createContact(UserId userId, String firstName, String lastName, String email, String phone,
            String notes) {
        synchronized (node) {
            return createContactWithId(HexFormat.of().formatHex(node.nextEntityId(data)), userId, firstName,
                    lastName, email, phone, notes);
        }
    }

    private Contact createContactWithId(String contactId, UserId userId, String firstName, String lastName,
            String email, String phone, String notes) {
        validateContactUserId(userId, contactId);
        Contact contact = new Contact(contactId, userId, trim(firstName), trim(lastName), trim(email), trim(phone),
                trim(notes));
        if (contact.isEmpty())
            throw new IllegalArgumentException("A contact needs at least one field");
        recordOperation(Sync.UserOperationProto.newBuilder()
                .setKind(Sync.UserOperationProto.Kind.CONTACT_CREATE)
                .setContact(ContactList.toProto(contact))
                .build());
        return data.contacts.get(contact.contactId())
                .orElseThrow(() -> new IllegalStateException("Created contact is missing from the materialized state"));
    }

    public Contact createContactFromUser(UserId userId) {
        synchronized (node) {
            Objects.requireNonNull(userId);
            var existing = data.contacts.findByUserId(userId);
            if (existing.isPresent())
                return existing.get();
            return createContact(userId, "", "", "", "", "");
        }
    }

    public Contact updateContact(String contactId, UserId userId, String firstName, String lastName, String email,
            String phone, String notes) {
        synchronized (node) {
            Contact existing = data.contacts.get(contactId)
                    .orElseThrow(() -> new IllegalArgumentException("Unknown contact " + contactId));
            validateContactUserId(userId, contactId);
            Contact updated = new Contact(contactId, userId, trim(firstName), trim(lastName), trim(email), trim(phone),
                    trim(notes));
            if (updated.isEmpty())
                throw new IllegalArgumentException("A contact needs at least one field");

            var operations = new java.util.ArrayList<Sync.UserOperationProto>();
            if (!Objects.equals(existing.userId(), updated.userId()))
                operations.add(Sync.UserOperationProto.newBuilder()
                        .setKind(Sync.UserOperationProto.Kind.CONTACT_UPDATE)
                        .setContactId(com.google.protobuf.ByteString.copyFrom(HexFormat.of().parseHex(contactId)))
                        .setContactField(ContactList.protoField(Contact.Field.USER_ID))
                        .setContactUserId(updated.userId() == null ? com.google.protobuf.ByteString.EMPTY
                                : com.google.protobuf.ByteString.copyFrom(updated.userId().bytes()))
                        .build());
            addTextUpdate(operations, contactId, Contact.Field.FIRST_NAME, existing.firstName(),
                    updated.firstName());
            addTextUpdate(operations, contactId, Contact.Field.LAST_NAME, existing.lastName(), updated.lastName());
            addTextUpdate(operations, contactId, Contact.Field.EMAIL, existing.email(), updated.email());
            addTextUpdate(operations, contactId, Contact.Field.PHONE, existing.phone(), updated.phone());
            addTextUpdate(operations, contactId, Contact.Field.NOTES, existing.notes(), updated.notes());
            recordOperations(operations);
            return data.contacts.get(contactId)
                    .orElseThrow(
                            () -> new IllegalStateException("Updated contact is missing from the materialized state"));
        }
    }

    public void deleteContact(String contactId) {
        synchronized (node) {
            if (data.contacts.get(contactId).isEmpty())
                return;
            recordOperation(Sync.UserOperationProto.newBuilder()
                    .setKind(Sync.UserOperationProto.Kind.CONTACT_DELETE)
                    .setContactId(com.google.protobuf.ByteString.copyFrom(HexFormat.of().parseHex(contactId)))
                    .build());
        }
    }

    public String contactLabel(UserId userId) {
        synchronized (node) {
            if (data.userId().equals(userId))
                return "you";
            var contact = data.contacts.findByUserId(userId);
            if (contact.isPresent())
                return contact.get().displayName();
            var localUser = node.users.get(userId);
            if (localUser != null)
                return localUser.localName;
            return "User " + ContactList.shortKey(userId);
        }
    }

    private void addTextUpdate(List<Sync.UserOperationProto> operations, String contactId, Contact.Field field,
            String previous, String value) {
        if (Objects.equals(previous, value))
            return;
        operations.add(Sync.UserOperationProto.newBuilder()
                .setKind(Sync.UserOperationProto.Kind.CONTACT_UPDATE)
                .setContactId(com.google.protobuf.ByteString.copyFrom(HexFormat.of().parseHex(contactId)))
                .setContactField(ContactList.protoField(field))
                .setContactValue(value)
                .build());
    }

    private void validateContactUserId(UserId userId, String exceptContactId) {
        if (userId == null)
            return;
        if (userId.equals(data.userId()))
            throw new IllegalArgumentException("A contact cannot reference the owner");
        var existing = data.contacts.findByUserId(userId);
        if (existing.isPresent() && !existing.get().contactId().equals(exceptContactId))
            throw new IllegalArgumentException("User is already linked to contact " + existing.get().displayName());
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private void recordOperations(List<Sync.UserOperationProto> operations) {
        if (operations.isEmpty())
            return;
        synchronized (node) {
            for (var operation : operations) {
                data.fileSystem.apply(operation);
                data.contacts.apply(operation);
                node.recordLocalOperation(data, operation.toByteArray());
            }
        }
    }

    public void syncFrom(PeerId otherId) {
        syncFrom(otherId, 100, 1_000_000);
    }

    public void syncFrom(PeerId otherId, int maxOperations, int byteBudget) {
        if (maxOperations <= 0 || byteBudget <= 0)
            throw new IllegalArgumentException("Transfer limits must be positive");
        var peer = node.network.nodes.get(otherId);
        if (peer == null) {
            int transferCount = 0;
            int bytesTransferred = 0;
            for (var unitId : data.operationUnitIds()) {
                while (transferCount < maxOperations && bytesTransferred < byteBudget) {
                    Sync.RemoteSyncRequestProto request;
                    synchronized (node) {
                        request = buildRemoteSyncRequest(unitId, 1, byteBudget - bytesTransferred);
                    }
                    var response = node.exchangeRemote(otherId, request);
                    synchronized (node) {
                        applyRemoteSyncResponse(otherId, response);
                    }
                    transferCount += response.hasTransfer() ? 1 : 0;
                    if (response.hasTransfer())
                        bytesTransferred += response.getTransfer().getBytes().size();
                    if (!response.hasTransfer() || !hasMissingRemoteOperations(response, unitId))
                        break;
                }
                if (transferCount >= maxOperations || bytesTransferred >= byteBudget)
                    break;
            }
            node.deliverPendingMessages();
            return;
        }
        synchronized (node) {
            syncFromLocal(peer, maxOperations, byteBudget);
        }
        node.deliverPendingMessages();
    }

    private boolean hasMissingRemoteOperations(Sync.RemoteSyncResponseProto response, SyncUnitId unitId) {
        synchronized (node) {
            return response.getMaxOperationClockList().stream()
                    .filter(entry -> SyncUnitId.fromBytes(entry.getSyncUnitId().toByteArray()).equals(unitId))
                    .anyMatch(entry -> data.maxOperationClock(unitId).getOrDefault(entry.getNodeId(), 0L)
                            < entry.getClock());
        }
    }

    private void syncFromLocal(Node peer, int maxOperations, int byteBudget) {
        var peerData = peer.users.get(data.userId());
        if (peerData == null)
            throw new IllegalArgumentException("Peer does not host user " + data.userId());

        int transferCount = 0;
        int bytesTransferred = 0;
        for (var unitId : data.operationUnitIds()) {
            var sources = new java.util.TreeSet<String>();
            sources.addAll(data.maxOperationClock(unitId).keySet());
            sources.addAll(data.operationSources(unitId));
            sources.addAll(peerData.operationSources(unitId));
            var fromClock = new java.util.TreeMap<String, Long>();
            var offsets = new java.util.HashMap<String, Integer>();
            for (var source : sources) {
                fromClock.put(source, data.maxOperationClock(unitId).getOrDefault(source, 0L));
                var partial = data.retrievalTree(unitId).get(source);
                if (partial != null)
                    offsets.put(source, partial.receivedLength);
            }
            while (transferCount < maxOperations && bytesTransferred < byteBudget) {
                var transfer = peerData.serveOne(unitId, fromClock, offsets, byteBudget - bytesTransferred);
                if (transfer == null)
                    break;
                data.receive(transfer, node);
                transferCount++;
                bytesTransferred += transfer.bytes.length;
                if (!transfer.complete)
                    break;
                fromClock.put(transfer.id.nodeKey,
                        data.maxOperationClock(unitId).getOrDefault(transfer.id.nodeKey, 0L));
                offsets.remove(transfer.id.nodeKey);
            }
            if (transferCount >= maxOperations || bytesTransferred >= byteBudget)
                break;
        }
        mergeStaging();
        data.activeNodeSet.mergeFrom(peerData.activeNodeSet, node.nodeId(), peer.nodeId(), node::nextClock);
        data.activeNodeSet.updateLeaving(node.nodeId(), data.maxOperationClock(data.syncUnitId()), node::nextClock);
        node.syncHomeActiveNodeSet(data, peerData.activeNodeSet, peer.nodeId());
        node.persistState();
    }

    Sync.RemoteSyncRequestProto buildRemoteSyncRequest(SyncUnitId unitId, int maxOperations, int byteBudget) {
        synchronized (node) {
            var sources = new java.util.TreeSet<String>();
            data.activeNodeSet.nodes.stream().map(NodeId::hex).forEach(sources::add);
            sources.addAll(data.maxOperationClock(unitId).keySet());
            sources.addAll(data.operationSources(unitId));
            var request = Sync.RemoteSyncRequestProto.newBuilder()
                    .setUserId(com.google.protobuf.ByteString.copyFrom(data.userId().bytes()))
                    .setRequesterUserPublicKey(
                            com.google.protobuf.ByteString.copyFrom(data.userKey.publicKey().bytes()))
                    .setOperationSyncUnitId(com.google.protobuf.ByteString.copyFrom(unitId.bytes()))
                    .setMaxOperations(maxOperations)
                    .setByteBudget(byteBudget);
            for (String source : sources) {
                request.addFromClock(Sync.OperationClockProto.newBuilder()
                        .setNodeId(source)
                        .setClock(data.maxOperationClock(unitId).getOrDefault(source, 0L)));
                var partial = data.retrievalTree(unitId).get(source);
                if (partial != null)
                    request.addOffsets(Sync.OperationOffsetProto.newBuilder()
                            .setNodeId(source)
                            .setOffset(partial.receivedLength));
            }
            return Node.signRemoteRequest(request.build(), data.userKey);
        }
    }

    void applyRemoteSyncResponse(PeerId peerId, Sync.RemoteSyncResponseProto response) {
        synchronized (node) {
            applyRemoteSyncResponseLocked(peerId, response);
        }
    }

    private void applyRemoteSyncResponseLocked(PeerId peerId, Sync.RemoteSyncResponseProto response) {
        if (!response.getUserFound())
            throw new IllegalArgumentException("Remote peer does not host user " + data.userId());
        // The response advertises every source the remote knows, including nodes this
        // node has never seen. Seed them at clock zero so the next request asks for
        // their operations; a non-zero value would incorrectly claim they are already
        // present locally.
        for (var entry : response.getMaxOperationClockList())
            data.maxOperationClock(SyncUnitId.fromBytes(entry.getSyncUnitId().toByteArray()))
                    .putIfAbsent(entry.getNodeId(), 0L);
        if (response.hasTransfer()) {
            var remote = response.getTransfer();
            var id = new Node.OperationId(remote.getLamportClock(), NodeId.fromBytes(remote.getNodeId().toByteArray()));
            data.receive(new Node.Transfer(SyncUnitId.fromBytes(remote.getSyncUnitId().toByteArray()), id,
                    remote.getTotalLength(), remote.getOffset(),
                    remote.getBytes().toByteArray(), remote.getSignature().toByteArray(), remote.getComplete()), node);
        }
        var activeNodeSet = new ActiveNodeSet();
        Node.loadActiveNodeSet(response.getActiveNodeSet(), activeNodeSet);
        mergeStaging();
        var senderNodeId = node.nodeIdFor(peerId);
        data.activeNodeSet.mergeFrom(activeNodeSet, node.nodeId(), senderNodeId, node::nextClock);
        data.activeNodeSet.updateLeaving(node.nodeId(), data.maxOperationClock(data.syncUnitId()), node::nextClock);
        node.syncHomeActiveNodeSet(data, activeNodeSet, senderNodeId);
        node.persistState();
    }

    public record DirectoryEntry(String name, boolean directory) {
    }

    public java.util.List<DirectoryEntry> listDirectory(String path) {
        synchronized (node) {
            var result = new java.util.ArrayList<DirectoryEntry>();
            forEachDirectory(path, result::add);
            return result;
        }
    }

    /**
     * Streams directory entries to the consumer without materializing the list.
     * The node lock is held while iterating; the consumer must not call back
     * into the node or perform blocking work.
     */
    public void forEachDirectory(String path, java.util.function.Consumer<DirectoryEntry> consumer) {
        synchronized (node) {
            data.fileSystem.forEachDirectory(path,
                    entry -> consumer.accept(new DirectoryEntry(entry.name(), entry.directory())));
        }
    }

    public void createDirectory(String path) {
        synchronized (node) {
            FullGuid parentId = data.fileSystem.resolveParent(path);
            String name = data.fileSystem.leafName(path);
            data.fileSystem.requireAvailableName(parentId, name, null);
            recordOperation(Sync.UserOperationProto.newBuilder()
                    .setKind(Sync.UserOperationProto.Kind.CREATE_DIRECTORY)
                    .setEntityId(com.google.protobuf.ByteString.copyFrom(node.nextEntityId(data, data.fileUnitId())))
                    .setParentId(com.google.protobuf.ByteString.copyFrom(parentId.bytes()))
                    .setName(name)
                    .build());
        }
    }

    public void createFile(String path) {
        synchronized (node) {
            FullGuid parentId = data.fileSystem.resolveParent(path);
            String name = data.fileSystem.leafName(path);
            data.fileSystem.requireAvailableName(parentId, name, null);
            recordOperation(Sync.UserOperationProto.newBuilder()
                    .setKind(Sync.UserOperationProto.Kind.CREATE_FILE)
                    .setEntityId(com.google.protobuf.ByteString.copyFrom(node.nextEntityId(data, data.fileUnitId())))
                    .setParentId(com.google.protobuf.ByteString.copyFrom(parentId.bytes()))
                    .setName(name)
                    .build());
        }
    }

    public byte[] readFile(String path) {
        synchronized (node) {
            return data.fileSystem.readFile(path);
        }
    }

    public boolean exists(String path) {
        synchronized (node) {
            return data.fileSystem.exists(path);
        }
    }

    public boolean isDirectory(String path) {
        synchronized (node) {
            return data.fileSystem.isDirectory(path);
        }
    }

    public long fileSize(String path) {
        synchronized (node) {
            return data.fileSystem.fileSize(path);
        }
    }

    public void writeFile(String path, long offset, byte[] bytes) {
        synchronized (node) {
            FullGuid entityId = data.fileSystem.resolveFile(path);
            if (offset < 0 || offset > Integer.MAX_VALUE || bytes.length > Integer.MAX_VALUE - offset)
                throw new IllegalArgumentException("File range exceeds the supported size");
            recordOperation(Sync.UserOperationProto.newBuilder()
                    .setKind(Sync.UserOperationProto.Kind.WRITE_FILE)
                    .setEntityId(com.google.protobuf.ByteString.copyFrom(entityId.bytes()))
                    .setOffset(offset)
                    .setData(com.google.protobuf.ByteString.copyFrom(bytes))
                    .build());
        }
    }

    public void truncateFile(String path, long size) {
        synchronized (node) {
            FullGuid entityId = data.fileSystem.resolveFile(path);
            if (size < 0 || size > Integer.MAX_VALUE)
                throw new IllegalArgumentException("File size exceeds the supported range");
            recordOperation(Sync.UserOperationProto.newBuilder()
                    .setKind(Sync.UserOperationProto.Kind.TRUNCATE_FILE)
                    .setEntityId(com.google.protobuf.ByteString.copyFrom(entityId.bytes()))
                    .setSize(size)
                    .build());
        }
    }

    public void rename(String path, String newName) {
        synchronized (node) {
            FullGuid entityId = data.fileSystem.resolve(path);
            FullGuid parentId = data.fileSystem.resolveParent(path);
            if (isRootDirectory(entityId))
                throw new IllegalArgumentException("Cannot rename the user root directory");
            data.fileSystem.requireAvailableName(parentId, newName, entityId);
            recordOperation(Sync.UserOperationProto.newBuilder()
                    .setKind(Sync.UserOperationProto.Kind.RENAME)
                    .setEntityId(com.google.protobuf.ByteString.copyFrom(entityId.bytes()))
                    .setNewName(newName)
                    .build());
        }
    }

    public void move(String path, String newPath) {
        synchronized (node) {
            FullGuid entityId = data.fileSystem.resolve(path);
            FullGuid newParentId = data.fileSystem.resolveParent(newPath);
            String newName = data.fileSystem.leafName(newPath);
            data.fileSystem.validateMove(entityId, newParentId, newName);
            recordOperation(Sync.UserOperationProto.newBuilder()
                    .setKind(Sync.UserOperationProto.Kind.MOVE)
                    .setEntityId(com.google.protobuf.ByteString.copyFrom(entityId.bytes()))
                    .setNewParentId(com.google.protobuf.ByteString.copyFrom(newParentId.bytes()))
                    .setNewName(newName)
                    .build());
        }
    }

    public void delete(String path) {
        synchronized (node) {
            FullGuid entityId = data.fileSystem.resolve(path);
            if (isRootDirectory(entityId))
                throw new IllegalArgumentException("Cannot delete the user root directory");
            recordOperation(Sync.UserOperationProto.newBuilder()
                    .setKind(Sync.UserOperationProto.Kind.DELETE)
                    .setEntityId(com.google.protobuf.ByteString.copyFrom(entityId.bytes()))
                    .build());
        }
    }

    private boolean isRootDirectory(FullGuid id) {
        return id.equals(FullGuid.fromBytes(data.rootDirectoryGuid));
    }

    private void recordOperation(Sync.UserOperationProto operation) {
        synchronized (node) {
            data.fileSystem.apply(operation);
            data.contacts.apply(operation);
            node.recordLocalOperation(data, operation.toByteArray());
        }
    }

    public void startLeaving(PeerId leavingPeerId) {
        synchronized (node) {
            var leavingNode = node.network.nodes.get(leavingPeerId);
            if (leavingNode == null)
                throw new IllegalArgumentException("Unknown peer " + leavingPeerId);
            if (leavingNode == node)
                throw new IllegalArgumentException("A node cannot initiate its own leave process");
            if (!data.activeNodeSet.nodes.contains(leavingNode.nodeId()))
                throw new IllegalArgumentException("Peer is not active for this user");
            String processId = UUID.randomUUID().toString();
            if (data.activeNodeSet.startLeaving(leavingNode.nodeId(), processId,
                    data.maxOperationClock(data.syncUnitId()), node.nodeId(), node::nextClock))
                node.mirrorStartLeaving(data, leavingNode.nodeId(), processId);
            node.persistState();
        }
    }

    private void mergeStaging() {
        if (data.operationUnitIds().stream().map(data::operationLog)
                .allMatch(log -> log.staging().isEmpty() && log.local().isEmpty()))
            return;
        var state = UserState.replayFromState(node.dataStorage, data.guidMapper, data.snapshotState, data.userId(),
                data.operationLog(data.fileUnitId()).all().values(),
                data.operationLog(data.syncUnitId()).all().values());
        data.fileSystem = state.fileSystem;
        data.contacts = state.contacts;
        for (var unitId : data.operationUnitIds()) {
            var log = data.operationLog(unitId);
            for (var operation : log.local().operations())
                log.accepted().put(operation.id, operation);
            for (var operation : log.staging().operations())
                log.accepted().put(operation.id, operation);
            log.local().clear();
            log.staging().clear();
        }
        node.applyParticipationOperations(data);
        node.rebuildInboxMessages(data);
    }

    void rebuildCurrentState() {
        synchronized (node) {
            var state = UserState.replayFromState(node.dataStorage, data.guidMapper, data.snapshotState,
                    data.userId(), data.operationLog(data.fileUnitId()).all().values(),
                    data.operationLog(data.syncUnitId()).all().values());
            data.fileSystem = state.fileSystem;
            data.contacts = state.contacts;
        }
    }

    public boolean truncateStableLog() {
        synchronized (node) {
            return truncateStableLogLocked();
        }
    }

    private boolean truncateStableLogLocked() {
        for (var unitId : data.operationUnitIds()) {
            var activeNodes = unitId.equals(data.syncUnitId())
                    ? data.activeNodeSet
                    : node.syncUnits.get(unitId).activeNodeSet;
            Node.OperationId stable = null;
            for (NodeId source : activeNodes.nodes) {
                long sourceClock = data.maxKnownOperationClock(source.hex());
                if (sourceClock == 0)
                    continue;
                var candidate = new Node.OperationId(
                        sourceClock, source);
                if (stable == null || candidate.compareTo(stable) < 0)
                    stable = candidate;
            }
            if (stable == null)
                continue;
            var stableId = stable;
            var accepted = data.operationLog(unitId).accepted();
            Iterable<Node.Operation> removable = () -> java.util.stream.StreamSupport
                    .stream(accepted.operations().spliterator(), false)
                    .filter(operation -> operation.id.compareTo(stableId) < 0)
                    .filter(NodeUserHandle::isTruncatableOperation).iterator();
            if (!removable.iterator().hasNext())
                continue;
            Iterable<Node.Operation> fileOperations;
            Iterable<Node.Operation> userOperations;
            if (unitId.equals(data.fileUnitId()) && unitId.equals(data.syncUnitId())) {
                fileOperations = removable;
                userOperations = removable;
            } else if (unitId.equals(data.fileUnitId())) {
                fileOperations = removable;
                userOperations = List.of();
            } else {
                fileOperations = List.of();
                userOperations = removable;
            }
            var snapshot = UserState.replayFromState(node.dataStorage, data.guidMapper, data.snapshotState,
                    data.userId(), fileOperations, userOperations);
            data.snapshotState = snapshot.serializeState();
            for (var operation : removable)
                accepted.remove(operation.id);
            rebuildCurrentState();
            node.persistState();
            return true;
        }
        return false;
    }

    private static boolean isTruncatableOperation(Node.Operation operation) {
        try {
            var kind = Sync.UserOperationProto.parseFrom(operation.payload).getKind();
            return kind != Sync.UserOperationProto.Kind.DIRECT_MESSAGE
                    && kind != Sync.UserOperationProto.Kind.RECEIVE_MESSAGE
                    && kind != Sync.UserOperationProto.Kind.SET_SHARED_FOLDER_LABEL
                    && kind != Sync.UserOperationProto.Kind.PARTICIPATE_SYNC_UNIT
                    && kind != Sync.UserOperationProto.Kind.LEAVE_SYNC_UNIT;
        } catch (com.google.protobuf.InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("Invalid user operation payload", e);
        }
    }
}