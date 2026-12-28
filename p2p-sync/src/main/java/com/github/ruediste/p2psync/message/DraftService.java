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

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.message.Message.FileAttachment;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.sync.PartsHasher;
import com.google.protobuf.ByteString;

/**
 * Writes the texts and files of drafts, see {@code doc/messages.md}. Changes
 * without such content are made by the methods of {@link DraftStore}. Drafts are
 * sent by {@link MessageService#sendDraft}. None of the methods may be called
 * while holding the node lock.
 */
public final class DraftService {
    private final Node node;
    private final PartialMessageService partialMessages;

    public DraftService(Node node, PartialMessageService partialMessages) {
        this.node = node;
        this.partialMessages = partialMessages;
    }

    /**
     * Creates a draft.
     *
     * @param recipient {@code null} if there is none yet
     * @return the id of the draft
     */
    public FullGuid create(UserId owner, UserId recipient, String text) {
        FullGuid id = modify(owner, store -> store.drafts.nextId());
        record(owner, null, DraftOperations.create(id, recipient), text);
        return id;
    }

    /**
     * Sets the recipient and the text of a draft. Does nothing if they did not
     * change.
     *
     * @throws NoSuchElementException if the draft does not exist
     */
    public void update(UserId owner, FullGuid id, UserId recipient, String text) {
        Draft draft = read(owner, store -> store.drafts.require(id));
        boolean recipientChanged = !Objects.equals(draft.recipient(), recipient);
        ByteString operation = DraftOperations.update(id, recipientChanged, recipient);
        if (!text.equals(text(owner, id)))
            record(owner, id, operation, text);
        else if (recipientChanged)
            node.modify(() -> {
                node.userSyncUnit(owner).messages.drafts.require(id);
                node.userSyncUnit(owner).messages.drafts.record(operation, null, null);
            });
    }

    /**
     * The whole text of a draft.
     *
     * @throws NoSuchElementException if the draft does not exist
     */
    public String text(UserId owner, FullGuid id) {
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
    public FullGuid addFile(UserId owner, FullGuid draftId, Path path) {
        FileAttachment file = describe(path);
        FullGuid id = modify(owner, store -> {
            store.drafts.checkCanAttach(draftId);
            return store.drafts.nextId();
        });
        try (InputStream in = Files.newInputStream(path)) {
            record(owner, draftId, DraftOperations.addAttachment(draftId, id, file), in, file.size(),
                    path.toString());
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + path + ": " + e.getMessage(), e);
        }
        return id;
    }

    private static FileAttachment describe(Path file) {
        try {
            if (!Files.isRegularFile(file))
                throw new IllegalArgumentException(file + " is not a file");
            String mediaType = Files.probeContentType(file);
            return new FileAttachment(file.getFileName().toString(),
                    mediaType == null ? "application/octet-stream" : mediaType, Files.size(file),
                    Message.TEXT_PART + 1);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + file + ": " + e.getMessage(), e);
        }
    }

    private void record(UserId owner, FullGuid draftId, ByteString operation, String text) {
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
     * @param draftId the draft which has to exist, {@code null} when creating one
     * @param name    of the data, for error messages
     */
    private void record(UserId owner, FullGuid draftId, ByteString operation, InputStream data, long length,
            String name) throws IOException {
        MessageKey partial = partialMessages.nextKey(owner);
        try {
            var hasher = new PartsHasher().addPart(operation.toByteArray());
            partialMessages.copy(owner, partial, 1, data, length, name, hasher);
            byte[] contentHash = hasher.finish();
            node.modify(() -> {
                DraftStore drafts = node.userSyncUnit(owner).messages.drafts;
                if (draftId != null)
                    drafts.require(draftId);
                drafts.record(operation, partial, contentHash);
            });
        } catch (IOException e) {
            partialMessages.discard(owner, partial, new UncheckedIOException(e));
            throw e;
        } catch (RuntimeException e) {
            partialMessages.discard(owner, partial, e);
            throw e;
        }
    }

    private <T> T read(UserId owner, Function<MessageStore, T> reader) {
        return node.read(() -> reader.apply(node.userSyncUnit(owner).messages));
    }

    private <T> T modify(UserId owner, Function<MessageStore, T> modification) {
        return node.modifySilently(() -> modification.apply(node.userSyncUnit(owner).messages));
    }
}
