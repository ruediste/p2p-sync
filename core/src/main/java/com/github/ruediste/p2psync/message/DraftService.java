package com.github.ruediste.p2psync.message;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.function.Function;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.folder.SharedFolderInvite;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.message.Message.FileAttachment;
import com.github.ruediste.p2psync.message.Message.InviteAttachment;
import com.github.ruediste.p2psync.sync.DataPart;
import com.google.protobuf.ByteString;

/**
 * Writes the texts and files of drafts, see {@code doc/messages.md}. Changes
 * without such content are made by the methods of {@link DraftStore}. Drafts
 * are sent by {@link MessageService#sendDraft}. None of the methods may be
 * called while holding the device lock.
 */
public final class DraftService {
    private final Device device;
    private final PartialMessageService partialMessages;

    public DraftService(Device device, PartialMessageService partialMessages) {
        this.device = device;
        this.partialMessages = partialMessages;
    }

    /**
     * Creates a draft.
     *
     * @param recipient {@code null} if there is none yet
     * @return the id of the draft
     */
    public FullGuid create(ProfileId owner, ProfileId recipient, String text) {
        FullGuid id = modify(owner, store -> store.drafts.nextId());
        record(owner, null, content -> DraftOperations.create(id, recipient, content), text);
        return id;
    }

    /**
     * Sets the recipient and the text of a draft. Does nothing if they did not
     * change.
     *
     * @throws NoSuchElementException if the draft does not exist
     */
    public void update(ProfileId owner, FullGuid id, ProfileId recipient, String text) {
        Draft draft = read(owner, store -> store.drafts.require(id));
        boolean recipientChanged = !Objects.equals(draft.recipient(), recipient);
        if (!draft.text().equals(DataPart.of(text.getBytes(StandardCharsets.UTF_8))))
            record(owner, id, content -> DraftOperations.update(id, recipientChanged, recipient, content), text);
        else if (recipientChanged)
            device.modify(() -> {
                device.profileSyncUnit(owner).messages.drafts.require(id);
                device.profileSyncUnit(owner).messages.drafts
                        .record(DraftOperations.update(id, true, recipient, null), null);
            });
    }

    /**
     * The whole text of a draft.
     *
     * @throws NoSuchElementException if the draft does not exist
     */
    public String text(ProfileId owner, FullGuid id) {
        byte[] text = read(owner, store -> {
            store.drafts.require(id);
            return store.drafts.readText(id, 0, Math.toIntExact(store.drafts.textLength(id)));
        });
        return new String(text, StandardCharsets.UTF_8);
    }

    /**
     * Attaches a copy of a file to a draft. Blocks until the file has been copied.
     *
     * @return the id of the attachment
     * @throws NoSuchElementException   if the draft does not exist
     * @throws IllegalArgumentException if the file does not exist, or the draft has
     *                                  too many attachments
     */
    public FullGuid addFile(ProfileId owner, FullGuid draftId, Path path) {
        if (!Files.isRegularFile(path))
            throw new IllegalArgumentException(path + " is not a file");
        try (InputStream in = Files.newInputStream(path)) {
            return addFile(owner, draftId, path.getFileName().toString(), Files.probeContentType(path), in,
                    Files.size(path));
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + path + ": " + e.getMessage(), e);
        }
    }

    /**
     * Like {@link #addFile(ProfileId, FullGuid, Path)}, for a file which is not in the
     * file system.
     *
     * @param mediaType {@code null} if not known
     * @param length    the number of bytes which are going to be read
     */
    public FullGuid addFile(ProfileId owner, FullGuid draftId, String name, String mediaType, InputStream data,
            long length) {
        FullGuid id = modify(owner, store -> {
            store.drafts.checkCanAttach(draftId);
            return store.drafts.nextId();
        });
        try {
            record(owner, draftId, content -> DraftOperations.addAttachment(draftId, id,
                    new FileAttachment(name, mediaType == null ? "application/octet-stream" : mediaType, content,
                            Message.TEXT_PART + 1)),
                    data, length, name);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + name + ": " + e.getMessage(), e);
        }
        return id;
    }

    /**
     * Attaches an invitation to a shared folder to a draft.
     *
     * @throws NoSuchElementException   if the draft does not exist
     * @throws IllegalArgumentException if the draft has too many attachments
     */
    public FullGuid addInvite(ProfileId owner, FullGuid draftId, SharedFolderInvite invite) {
        return device.modify(() -> device.profileSyncUnit(owner).messages.drafts.addAttachment(draftId,
                new InviteAttachment(invite)));
    }

    private void record(ProfileId owner, FullGuid draftId, Function<DataPart, ByteString> operation, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        try {
            record(owner, draftId, operation, new ByteArrayInputStream(bytes), bytes.length, "The text");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Records an operation changing a draft, with a single data part. The data is
     * copied chunk by chunk.
     *
     * @param draftId   the draft which has to exist, {@code null} when creating one
     * @param operation creates the operation, given the description of the data
     * @param name      of the data, for error messages
     */
    private void record(ProfileId owner, FullGuid draftId, Function<DataPart, ByteString> operation, InputStream data,
            long length, String name) throws IOException {
        MessageKey partial = partialMessages.nextKey(owner);
        try {
            DataPart content = partialMessages.copy(owner, partial, 1, data, length, name);
            device.modify(() -> {
                DraftStore drafts = device.profileSyncUnit(owner).messages.drafts;
                if (draftId != null)
                    drafts.require(draftId);
                drafts.record(operation.apply(content), partial);
            });
        } catch (IOException e) {
            partialMessages.discard(owner, partial, new UncheckedIOException(e));
            throw e;
        } catch (RuntimeException e) {
            partialMessages.discard(owner, partial, e);
            throw e;
        }
    }

    private <T> T read(ProfileId owner, Function<MessageStore, T> reader) {
        return device.read(() -> reader.apply(device.profileSyncUnit(owner).messages));
    }

    private <T> T modify(ProfileId owner, Function<MessageStore, T> modification) {
        return device.modifySilently(() -> modification.apply(device.profileSyncUnit(owner).messages));
    }
}
