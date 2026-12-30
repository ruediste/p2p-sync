package com.github.ruediste.p2psync.message;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.sync.DataPart;
import com.google.protobuf.ByteString;

/**
 * Supports authoring and sending drafts, and receiving messages. In all cases,
 * the data is first put into a partial message, and then taken over by an
 * operation, see {@code doc/messages.md}:
 * <ul>
 * <li><b>Authoring a draft:</b> {@link DraftService} copies the text or a file
 * into a partial message, calculates its hash at the same time, and records the
 * operation changing the draft.</li>
 * <li><b>Sending a draft:</b> {@link MessageService} keeps a copy of the text
 * in a partial message, so the draft can be changed while the message is being
 * signed. The operation sending the message takes over this copy.</li>
 * <li><b>Receiving a message:</b> {@link MessageReceptionService} adds the data
 * to a partial message as it arrives, after verifying the signature. Once it is
 * complete, the operation adding the message to the inbox is recorded.</li>
 * </ul>
 * This class provides the steps they share: copying the data, and removing
 * partial messages which are not going to be completed.
 *
 * <p>
 * The device lock is only held for one chunk of data at a time, so the device
 * remains usable while large files are processed. The methods must therefore
 * not be called while holding the device lock.
 */
public final class PartialMessageService {
    /** The amount of data read or written while holding the device lock. */
    static final int CHUNK_SIZE = 1024 * 1024;
    private static final long PARTIAL_MESSAGE_TTL_MILLIS = TimeUnit.DAYS.toMillis(7);

    private final Device device;

    public PartialMessageService(Device device) {
        this.device = device;
    }

    /**
     * Removes the partial messages which are not going to be completed.
     *
     * @param starting whether the device is starting, so no message can be in
     *                 progress
     */
    public void removeAbandoned(boolean starting) {
        device.modifySilently(() -> {
            device.profileSyncUnits().forEach(unit -> unit.messages.partialMessages.removeAbandoned(
                    System.currentTimeMillis() - PARTIAL_MESSAGE_TTL_MILLIS, starting));
            return null;
        });
    }

    /** See {@link PartialMessageStore#nextKey()}. */
    MessageKey nextKey(ProfileId owner) {
        return modify(owner, store -> store.partialMessages.nextKey());
    }

    /**
     * Copies data into a part of a partial message.
     *
     * @param name of the data, for error messages
     * @return describes the data. The hash is calculated while copying.
     * @throws IllegalStateException if the data does not have the given length
     */
    DataPart copy(ProfileId owner, MessageKey key, int part, InputStream data, long length, String name)
            throws IOException {
        var digest = DataPart.newDigest();
        long offset = 0;
        do {
            byte[] chunk = data.readNBytes((int) Math.min(CHUNK_SIZE, length - offset));
            if (chunk.length == 0 && offset < length)
                throw new IllegalStateException(name + " was changed while copying it");
            digest.update(chunk);
            long chunkOffset = offset;
            modify(owner, store -> {
                store.partialMessages.write(key, part, chunkOffset, chunk, length);
                return null;
            });
            offset += chunk.length;
        } while (offset < length);
        if (data.read() >= 0)
            throw new IllegalStateException(name + " was changed while copying it");
        return new DataPart(length, ByteString.copyFrom(digest.digest()));
    }

    /** Removes a partial message which is not needed anymore. */
    void discard(ProfileId owner, MessageKey key) {
        modify(owner, store -> {
            store.partialMessages.remove(key);
            return null;
        });
    }

    /** Removes a partial message after a failure. */
    void discard(ProfileId owner, MessageKey key, RuntimeException reason) {
        try {
            discard(owner, key);
        } catch (RuntimeException e) {
            // for example if the device has been closed. It is removed later.
            reason.addSuppressed(e);
        }
    }

    private <T> T modify(ProfileId owner, Function<MessageStore, T> modification) {
        return device.modifySilently(() -> modification.apply(device.profileSyncUnit(owner).messages));
    }
}
