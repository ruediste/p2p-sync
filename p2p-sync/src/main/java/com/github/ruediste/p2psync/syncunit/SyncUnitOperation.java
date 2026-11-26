package com.github.ruediste.p2psync.syncunit;

import java.util.Arrays;
import java.util.Objects;

import com.github.ruediste.p2psync.identity.NodeId;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.crypto.PubKey;
import com.github.ruediste.p2psync.proto.Sync;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;

/**
 * A parsed entry of a SyncUnit operation log: either an authorization or a
 * content operation. The serialized form is what an {@link OperationTree}
 * stores.
 */
// todo: use inheritance instead of two fields
public final class SyncUnitOperation {
    public final OperationId id;
    public final SyncUnitAuthorization.Operation authorization;
    public final SyncUnitContentOperation content;

    private SyncUnitOperation(OperationId id, SyncUnitAuthorization.Operation authorization,
            SyncUnitContentOperation content) {
        this.id = id;
        this.authorization = authorization;
        this.content = content;
        if ((authorization == null) == (content == null))
            throw new IllegalArgumentException("A SyncUnit operation must have exactly one payload");
    }

    public static SyncUnitOperation authorization(SyncUnitAuthorization.Operation operation) {
        return new SyncUnitOperation(new OperationId(operation.lamportClock(), operation.nodeId()),
                operation, null);
    }

    public static SyncUnitOperation content(SyncUnitContentOperation operation) {
        return new SyncUnitOperation(new OperationId(operation.lamportClock(), operation.nodeId()),
                null, operation);
    }

    public byte[] signature() {
        return authorization != null ? authorization.signature() : content.signature();
    }

    /** The stored form: the serialized payload and the signature. */
    public Operation toStoredOperation() {
        var result = Sync.PersistedSyncUnitOperationProto.newBuilder();
        if (authorization != null)
            result.setAuthorization(persistAuthorization(authorization));
        else
            result.setContent(persistContent(content));
        return new Operation(id, result.build().toByteArray(), signature());
    }

    public static SyncUnitOperation parse(byte[] payload) {
        try {
            var stored = Sync.PersistedSyncUnitOperationProto.parseFrom(payload);
            return switch (stored.getOperationCase()) {
                case AUTHORIZATION -> authorization(parseAuthorization(stored.getAuthorization().toByteArray()));
                case CONTENT -> content(parseContent(stored.getContent().toByteArray()));
                case OPERATION_NOT_SET ->
                    throw new IllegalStateException("Persisted SyncUnit operation has no variant");
            };
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException("Invalid persisted SyncUnit operation", e);
        }
    }

    /** Whether two operations carry the same ID and the same content. */
    public static boolean same(SyncUnitOperation left, SyncUnitOperation right) {
        if (!left.id.equals(right.id))
            return false;
        if (left.authorization != null && right.authorization != null) {
            var a = left.authorization;
            var b = right.authorization;
            return a.unitId().equals(b.unitId()) && a.author().equals(b.author())
                    && a.action() == b.action() && Objects.equals(a.subject(), b.subject())
                    && a.role() == b.role() && Arrays.equals(a.signature(), b.signature());
        }
        if (left.content != null && right.content != null) {
            var a = left.content;
            var b = right.content;
            return a.unitId().equals(b.unitId()) && a.author().equals(b.author())
                    && a.kind() == b.kind() && a.key().equals(b.key())
                    && Arrays.equals(a.payload(), b.payload()) && Arrays.equals(a.signature(), b.signature());
        }
        return false;
    }

    private static Sync.PersistedSyncUnitAuthorizationOperationProto persistAuthorization(
            SyncUnitAuthorization.Operation operation) {
        return Sync.PersistedSyncUnitAuthorizationOperationProto.newBuilder()
                .setUnitId(ByteString.copyFrom(operation.unitId().bytes()))
                .setLamportClock(operation.lamportClock())
                .setNodeId(ByteString.copyFrom(operation.nodeId().bytes()))
                .setAuthorPublicKey(ByteString.copyFrom(operation.author().bytes()))
                .setAction(operation.action().ordinal())
                .setSubjectUserId(operation.subject() == null ? ByteString.EMPTY
                        : ByteString.copyFrom(operation.subject().bytes()))
                .setRole(operation.role() == null ? 0 : operation.role().ordinal() + 1)
                .setSignature(ByteString.copyFrom(operation.signature()))
                .build();
    }

    private static SyncUnitAuthorization.Operation parseAuthorization(byte[] payload) {
        try {
            var stored = Sync.PersistedSyncUnitAuthorizationOperationProto.parseFrom(payload);
            int action = stored.getAction();
            int role = stored.getRole();
            if (action < 0 || action >= SyncUnitAuthorization.Action.values().length
                    || role < 0 || role > SyncUnitAuthorization.Role.values().length)
                throw new IllegalStateException("Invalid persisted SyncUnit authorization operation");
            var subject = stored.getSubjectUserId().toByteArray();
            return new SyncUnitAuthorization.Operation(
                    SyncUnitId.fromBytes(stored.getUnitId().toByteArray()),
                    stored.getLamportClock(), NodeId.fromBytes(stored.getNodeId().toByteArray()),
                    PubKey.from(stored.getAuthorPublicKey().toByteArray()),
                    SyncUnitAuthorization.Action.values()[action],
                    subject.length == 0 ? null : UserId.fromBytes(subject),
                    role == 0 ? null : SyncUnitAuthorization.Role.values()[role - 1],
                    stored.getSignature().toByteArray());
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException("Invalid persisted SyncUnit authorization operation", e);
        }
    }

    private static Sync.PersistedSyncUnitContentOperationProto persistContent(
            SyncUnitContentOperation operation) {
        return Sync.PersistedSyncUnitContentOperationProto.newBuilder()
                .setUnitId(ByteString.copyFrom(operation.unitId().bytes()))
                .setLamportClock(operation.lamportClock())
                .setNodeId(ByteString.copyFrom(operation.nodeId().bytes()))
                .setAuthorPublicKey(ByteString.copyFrom(operation.author().bytes()))
                .setKind(operation.kind().ordinal())
                .setKey(operation.key())
                .setPayload(ByteString.copyFrom(operation.payload()))
                .setSignature(ByteString.copyFrom(operation.signature()))
                .build();
    }

    private static SyncUnitContentOperation parseContent(byte[] payload) {
        try {
            var stored = Sync.PersistedSyncUnitContentOperationProto.parseFrom(payload);
            int kind = stored.getKind();
            if (kind < 0 || kind >= SyncUnitContentOperation.Kind.values().length)
                throw new IllegalStateException("Invalid persisted SyncUnit content operation");
            return new SyncUnitContentOperation(
                    SyncUnitId.fromBytes(stored.getUnitId().toByteArray()),
                    stored.getLamportClock(), NodeId.fromBytes(stored.getNodeId().toByteArray()),
                    PubKey.from(stored.getAuthorPublicKey().toByteArray()),
                    SyncUnitContentOperation.Kind.values()[kind], stored.getKey(),
                    stored.getPayload().toByteArray(), stored.getSignature().toByteArray());
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException("Invalid persisted SyncUnit content operation", e);
        }
    }
}
