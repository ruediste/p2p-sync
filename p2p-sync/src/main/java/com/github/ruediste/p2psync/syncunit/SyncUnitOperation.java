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
public sealed interface SyncUnitOperation
        permits SyncUnitOperation.AuthorizationOperation, SyncUnitOperation.ContentOperation {

    record AuthorizationOperation(OperationId id, SyncUnitAuthorization.Operation payload)
            implements SyncUnitOperation {
        public AuthorizationOperation {
            Objects.requireNonNull(id);
            Objects.requireNonNull(payload);
            if (!id.equals(operationId(payload.lamportClock(), payload.nodeId())))
                throw new IllegalArgumentException("Authorization operation ID does not match its payload");
        }

        @Override
        public String clockPrefix() {
            return "a:";
        }

        @Override
        public byte[] signature() {
            return payload.signature();
        }

        @Override
        public Operation toStoredOperation() {
            var stored = Sync.PersistedSyncUnitOperationProto.newBuilder()
                    .setAuthorization(persistAuthorization(payload))
                    .build();
            return new Operation(id, stored.toByteArray(), signature());
        }
    }

    record ContentOperation(OperationId id, SyncUnitContentOperation payload) implements SyncUnitOperation {
        public ContentOperation {
            Objects.requireNonNull(id);
            Objects.requireNonNull(payload);
            if (!id.equals(operationId(payload.lamportClock(), payload.nodeId())))
                throw new IllegalArgumentException("Content operation ID does not match its payload");
        }

        @Override
        public String clockPrefix() {
            return "c:";
        }

        @Override
        public byte[] signature() {
            return payload.signature();
        }

        @Override
        public Operation toStoredOperation() {
            var stored = Sync.PersistedSyncUnitOperationProto.newBuilder()
                    .setContent(persistContent(payload))
                    .build();
            return new Operation(id, stored.toByteArray(), signature());
        }
    }

    OperationId id();

    String clockPrefix();

    byte[] signature();

    Operation toStoredOperation();

    static SyncUnitOperation authorization(SyncUnitAuthorization.Operation operation) {
        return new AuthorizationOperation(operationId(operation.lamportClock(), operation.nodeId()), operation);
    }

    static SyncUnitOperation content(SyncUnitContentOperation operation) {
        return new ContentOperation(operationId(operation.lamportClock(), operation.nodeId()), operation);
    }

    static SyncUnitOperation parse(byte[] payload) {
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

    /** Whether two operations carry the same ID, variant, and serialized payload. */
    static boolean same(SyncUnitOperation left, SyncUnitOperation right) {
        return left == right || left != null && right != null && left.getClass() == right.getClass()
                && left.id().equals(right.id())
                && Arrays.equals(left.toStoredOperation().payload, right.toStoredOperation().payload);
    }

    private static OperationId operationId(long clock, NodeId nodeId) {
        return new OperationId(clock, nodeId);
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
