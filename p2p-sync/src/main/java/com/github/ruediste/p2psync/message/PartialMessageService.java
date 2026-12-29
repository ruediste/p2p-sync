package com.github.ruediste.p2psync.message;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.sync.PartsHasher;
import com.google.protobuf.ByteString;

/**
 * Supports authoring and sending drafts, and receiving messages. In all cases,
 * the data is first put into a partial message, and then taken over by an
 * operation, see {@code doc/messages.md}:
 * <ul>
 * <li><b>Authoring a draft:</b> {@link DraftService} copies the text or a file
 * into a partial message and records the operation changing the draft.</li>
 * <li><b>Sending a draft:</b> {@link MessageService} keeps a copy of the text
 * in a partial message, so the draft can be changed while the message is being
 * signed. The operation sending the message takes over this copy.</li>
 * <li><b>Receiving a message:</b> {@link MessageReceptionService} adds the data
 * to a partial message as it arrives. Once it is complete and the signature is
 * verified, the operation adding the message to the inbox is recorded.</li>
 * </ul>
 * This class provides the steps they share: copying and hashing the data, and
 * removing partial messages which are not going to be completed.
 *
 * <p>
 * The node lock is only held for one chunk of data at a time, so the node
 * remains usable while large files are processed. The methods must therefore
 * not be called while holding the node lock.
 */
public final class PartialMessageService {
    /** The amount of data read or written while holding the node lock. */
    static final int CHUNK_SIZE = PartsHasher.CHUNK_SIZE;
    private static final long PARTIAL_MESSAGE_TTL_MILLIS = TimeUnit.DAYS.toMillis(7);

    private final Node node;

    public PartialMessageService(Node node) {
        this.node = node;
    }

    /**
     * Removes the partial messages which are not going to be completed.
     *
     * @param starting whether the node is starting, so no message can be in
     *                 progress
     */
    public void removeAbandoned(boolean starting) {
        node.modifySilently(() -> {
            node.userSyncUnits().forEach(unit -> unit.messages.partialMessages.removeAbandoned(
                    System.currentTimeMillis() - PARTIAL_MESSAGE_TTL_MILLIS, starting));
            return null;
        });
    }

    /** See {@link PartialMessageStore#nextKey()}. */
    MessageKey nextKey(UserId owner) {
        return modify(owner, store -> store.partialMessages.nextKey());
    }

    /**
     * Copies data into a part of a partial message, and adds it to the hasher.
     *
     * @param name of the data, for error messages
     * @throws IllegalStateException if the data does not have the given length
     */
    void copy(UserId owner, MessageKey key, int part, InputStream data, long length, String name,
            PartsHasher hasher) throws IOException {
        hasher.startPart(length);
        long offset = 0;
        do {
            byte[] chunk = data.readNBytes((int) Math.min(CHUNK_SIZE, length - offset));
            if (chunk.length == 0 && offset < length)
                throw new IllegalStateException(name + " was changed while copying it");
            hasher.update(chunk);
            long chunkOffset = offset;
            modify(owner, store -> {
                store.partialMessages.write(key, part, chunkOffset, chunk, length);
                return null;
            });
            offset += chunk.length;
        } while (offset < length);
        if (data.read() >= 0)
            throw new IllegalStateException(name + " was changed while copying it");
    }

    /** The hash of an operation which takes over the parts of a partial message. */
    byte[] operationHash(ByteString operation, UserId owner, MessageKey key, int lastPart) {
        var hasher = new PartsHasher().addPart(operation.toByteArray());
        hashParts(owner, key, lastPart, () -> {
        }, hasher);
        return hasher.finish();
    }

    /**
     * Adds all parts except the message object to the hashers.
     *
     * @param progress called after each chunk
     */
    void hashParts(UserId owner, MessageKey key, int lastPart, Runnable progress, PartsHasher... hashers) {
        for (int i = 1; i <= lastPart; i++) {
            int part = i;
            long length = read(owner, store -> store.partialMessages.length(key, part));
            for (PartsHasher hasher : hashers)
                hasher.startPart(length);
            for (long pos = 0; pos < length; pos += CHUNK_SIZE) {
                long offset = pos;
                byte[] data = read(owner, store -> store.partialMessages.read(key, part, offset, CHUNK_SIZE));
                for (PartsHasher hasher : hashers)
                    hasher.update(data);
                progress.run();
            }
        }
    }

    /** Removes a partial message which is not needed anymore. */
    void discard(UserId owner, MessageKey key) {
        modify(owner, store -> {
            store.partialMessages.remove(key);
            return null;
        });
    }

    /** Removes a partial message after a failure. */
    void discard(UserId owner, MessageKey key, RuntimeException reason) {
        try {
            discard(owner, key);
        } catch (RuntimeException e) {
            // for example if the node has been closed. It is removed later.
            reason.addSuppressed(e);
        }
    }

    private <T> T read(UserId owner, Function<MessageStore, T> reader) {
        return node.read(() -> reader.apply(node.userSyncUnit(owner).messages));
    }

    private <T> T modify(UserId owner, Function<MessageStore, T> modification) {
        return node.modifySilently(() -> modification.apply(node.userSyncUnit(owner).messages));
    }
}
