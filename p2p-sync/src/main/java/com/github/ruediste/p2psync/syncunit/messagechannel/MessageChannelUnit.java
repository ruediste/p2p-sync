package com.github.ruediste.p2psync.syncunit.messagechannel;

import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.proto.Sync;
import com.github.ruediste.p2psync.syncunit.SyncUnit;
import com.github.ruediste.p2psync.syncunit.SyncUnitAuthorization;
import com.github.ruediste.p2psync.syncunit.SyncUnitContentOperation;
import com.github.ruediste.p2psync.syncunit.SyncUnitHost;
import com.github.ruediste.p2psync.syncunit.SyncUnitId;
import com.github.ruediste.p2psync.syncunit.SyncUnitOperation;
import com.google.protobuf.InvalidProtocolBufferException;

/**
 * An append-only channel: every message is a content operation. There is no
 * derived state, the messages are read from the operation log on request.
 */
public final class MessageChannelUnit extends SyncUnit {
    /** A message in the order of the channel: by Lamport clock, then message ID. */
    public record Message(String messageId, UserId author, long lamportClock, Sync.SyncUnitMessageProto message) {
    }

    public MessageChannelUnit(SyncUnitHost host, SyncUnitId id, UserId creator) {
        super(host, id, SyncUnitAuthorization.Type.MESSAGE_CHANNEL, creator);
    }

    @Override
    protected SyncUnit newInstance(SyncUnitHost target) {
        return new MessageChannelUnit(target, id, creator);
    }

    @Override
    protected SyncUnitAuthorization.Action contentAction(SyncUnitContentOperation.Kind kind) {
        return kind == SyncUnitContentOperation.Kind.CHANNEL_MESSAGE ? SyncUnitAuthorization.Action.SEND_MESSAGE
                : null;
    }

    /** Sends a message and returns its ID. */
    public String send(UserId authorId, Sync.SyncUnitMessageProto message) {
        String messageId = UUID.randomUUID().toString();
        recordContent(authorId, SyncUnitContentOperation.Kind.CHANNEL_MESSAGE, messageId, message.toByteArray());
        return messageId;
    }

    public List<Message> messages(UserId readerId) {
        synchronized (host.lock()) {
            requireAccess(readerId, SyncUnitAuthorization.Action.VIEW);
            return java.util.stream.StreamSupport.stream(operations().spliterator(), false)
                    .filter(SyncUnitOperation.ContentOperation.class::isInstance)
                    .map(SyncUnitOperation.ContentOperation.class::cast)
                    .map(SyncUnitOperation.ContentOperation::payload)
                    .filter(content -> content.kind() == SyncUnitContentOperation.Kind.CHANNEL_MESSAGE)
                    .map(content -> {
                        try {
                            return new Message(content.key(), UserId.fromPublicKey(content.author()),
                                    content.lamportClock(), Sync.SyncUnitMessageProto.parseFrom(content.payload()));
                        } catch (InvalidProtocolBufferException e) {
                            throw new IllegalStateException("Invalid persisted channel message", e);
                        }
                    })
                    .sorted(Comparator.comparingLong(Message::lamportClock).thenComparing(Message::messageId))
                    .toList();
        }
    }
}
